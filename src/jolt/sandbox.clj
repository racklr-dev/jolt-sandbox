;; jolt.sandbox — a convenience layer over jolt-microvm for running code and
;; commands in a microVM sandbox.
;;
;; Two shapes:
;;   one-shot  (sb/run, sb/lang)      any image incl. distroless, cold boot each
;;                                     call, returns {:stdout :stderr :exit}
;;   warm      (sb/with-session, sb/make-sandbox) alpine ssh-session VM kept
;;                                     alive across many execs — for agents and
;;                                     long-running work
;;
;; A sandbox is ONE warm microVM. The multi-VM "pool" (LRU warm-set, admission,
;; hibernate/restore) is faraday.pool, layered on top of this.
(ns jolt.sandbox
  (:require [jolt.microvm :as vm]
            [jolt.microvm.stream :as strm]
            [jolt.sandbox.status :as status]))

;; -- language registry --------------------------------------------------------
(defonce ^:private languages
  (atom
   {:python        {:image "gcr.io/distroless/python3-debian13:latest"
                    :cmd (fn [code] ["/usr/bin/python3" "-c" code])}
    :python-alpine {:image "alpine:3.20"
                    :packages ["python3"]
                    :cmd (fn [code] ["/usr/bin/python3" "-c" code])}
    :node          {:image "gcr.io/distroless/nodejs22-debian13:latest"
                    :cmd (fn [code] ["/nodejs/bin/node" "-e" code])}
    :sh            {:image "alpine:3.20"
                    :cmd (fn [code] ["/bin/sh" "-c" code])}}))

(defn register-lang!
  "Register a language. entry: {:image ... :cmd (fn [code] [exe arg...])
  and optionally :packages [...] (apk packages to seed into an alpine base).
  Returns the language keyword."
  [lng entry]
  (swap! languages assoc lng entry)
  lng)

(defn langs
  "Return the set of registered language keywords."
  []
  (set (keys @languages)))

;; -- one-shot ----------------------------------------------------------------
(defn run
  "Run a command one-shot in a sandbox VM (direct-exec; any image incl.
  distroless, no SSH/shell). Returns {:stdout :stderr :exit}.
  opts: :image :cmd [exe arg...], :packages (alpine seed), :arch, :cpus,
  :memory-mib, :cache-dir, :project-dir, :timeout-ms, :vsock (see
  jolt.microvm.vsock — surface a host unix socket to the guest over
  virtio-vsock, in either direction; passed straight through to
  jolt.microvm/run-image!)."
  [opts]
  (vm/run-image! opts))

(defn lang
  "Run code in a registered language (one-shot). Returns {:stdout :stderr :exit}.
  opts: :timeout-ms, :cpus, :memory-mib, :cache-dir, :project-dir."
  [lng code & {:as opts}]
  (let [{:keys [image packages cmd]} (get @languages lng)]
    (when-not image
      (throw (ex-info "unknown language (see sb/langs, sb/register-lang!)" {:language lng})))
    (run (merge {:image image :packages packages :cmd (cmd code)} opts))))

;; -- warm sessions ------------------------------------------------------------
(defmacro with-session
  "Boot a warm VM (SSH session mode, alpine) and run body with vm bound;
  stop! it in a finally. opts is the vm/start! opts map."
  [[sym opts] & body]
  `(vm/with-vm [~sym ~opts] ~@body))

(defn session-exec!
  "Convenience: run a command on a warm VM session, throwing on nonzero exit."
  [vm command & {:keys [cwd timeout-ms] :or {timeout-ms 300000}}]
  (vm/exec! vm command :cwd cwd :timeout-ms timeout-ms))

;; -- sandbox (one warm VM) ----------------------------------------------------
(defrecord Sandbox [opts state])

(defn make-sandbox
  "Create a sandbox: one warm VM per opts, reused across execs. opts is the
  vm/start! opts map."
  [opts]
  (->Sandbox opts (atom {:vm nil :busy false})))

(defn- acquire [sandbox]
  (locking (:state sandbox)
    (loop []
      (let [s @(:state sandbox)]
        (if (:busy s)
          (do (Thread/sleep 10) (recur))
          (let [vm (or (:vm s) (vm/start! (:opts sandbox)))]
            (swap! (:state sandbox) assoc :busy true :vm vm)
            vm))))))

(defn- release [sandbox _vm]
  (swap! (:state sandbox) assoc :busy false)
  nil)

(defmacro with-sandbox
  "Check out the sandbox's warm VM, run body with vm bound, then return it warm."
  [vm-sym sandbox & body]
  `(let [~vm-sym (acquire ~sandbox)]
     (try
       ~@body
       (finally (release ~sandbox ~vm-sym)))))

(defn- with-sandbox* [sandbox f]
  (let [v (acquire sandbox)]
    (try (f v) (finally (release sandbox v)))))

(defn exec
  "Run a command on the sandbox's warm VM. Returns {:stdout :stderr :exit}, plus
  :interrupted? true when an :interrupt atom fired mid-command."
  [sandbox command & {:keys [cwd timeout-ms interrupt interrupt-poll-ms]
                      :or {timeout-ms 300000}}]
  (with-sandbox* sandbox (fn [v] (vm/exec v command :cwd cwd :timeout-ms timeout-ms
                                           :interrupt interrupt :interrupt-poll-ms interrupt-poll-ms))))

(defn exec!
  "Like exec but throws on nonzero exit."
  [sandbox command & {:keys [cwd timeout-ms] :or {timeout-ms 300000}}]
  (with-sandbox* sandbox (fn [v] (vm/exec! v command :cwd cwd :timeout-ms timeout-ms))))

(defn close!
  "Stop the sandbox's warm VM. Call only when no thread is inside with-sandbox."
  [sandbox]
  (locking (:state sandbox)
    (let [s @(:state sandbox)]
      (when-let [v (:vm s)] (vm/stop! v))
      (reset! (:state sandbox) {:vm nil :busy false})))
  :closed)

(defn add-egress!
  "Live-add {:domain s :port n} to the sandbox's egress allow-list without a
  reboot (the HITL 'allow' behind a failed network request). Returns the updated
  {:allow-domains .. :allow-ports ..}. Throws when the sandbox has no VM."
  [sandbox {:keys [domain port]}]
  (locking (:state sandbox)
    (let [vm (:vm @(:state sandbox))]
      (when-not vm (throw (ex-info "sandbox has no warm VM to edit egress on" {})))
      (vm/add-egress! vm {:domain domain :port port}))))

(defn warm!
  "Boot the sandbox's VM eagerly, so the first exec doesn't pay the boot (and any
  boot failure surfaces now, not on the first exec). Returns :warm; throws if
  the boot fails."
  [sandbox]
  (with-sandbox* sandbox (constantly :warm)))

;; -- streaming sessions (a jolt-exec daemon inside the guest) -------------------
;;
;; A warm VM can also be reached through a multiplexed stream session instead
;; of one SSH command per exec: jolt.microvm.stream delivers the jolt-exec
;; daemon into the guest (staging the glibc libs it needs) and N concurrent
;; streams share one connection. sb/exec stays the default — it needs no daemon
;; in the guest — but when the exec cadence is the cost, hold one session.

(defn stream-session
  "Open a multiplexed stream session into the sandbox's warm VM (booting it if
  needed — the first session pays the boot and the daemon staging). opts is a
  jolt.microvm.stream/session! opts map (:transport :tcp|:vsock, :vsock-port,
  :daemon-binary, :daemon-port, :connect-timeout-ms, :remote-dir); the warm VM
  is merged in as :vm. The caller owns the session: close! it when done (the VM
  keeps running; sb/close! is what stops it)."
  [sandbox opts]
  (with-sandbox* sandbox (fn [v] (strm/session! (merge {:vm v} opts)))))

(defmacro with-stream-session
  "Open a stream session on the sandbox's warm VM, bind it to sym, run body,
  close! the session in a finally. opts is the stream-session opts map."
  [[sym sandbox opts] & body]
  `(let [~sym (stream-session ~sandbox ~opts)]
     (try
       ~@body
       (finally (strm/close! ~sym)))))

(defn stream-run
  "Run one argv vector through the sandbox's stream session, answering
  {:stdout :stderr :exit} — the sb/exec shape over the stream transport.
  Opens and closes a session per call; for many commands, hold one session
  with with-stream-session and jolt.microvm.stream/run."
  [sandbox cmd opts]
  (with-stream-session [s sandbox opts] (strm/run s cmd)))

(defn status
  "Describe the sandbox: {:warm? bool :busy? bool :ip s :tap s :egress ..} (or
  {:warm? false} when no VM has booted yet). The :egress is the VM's resolved
  allow-list, so sandbox_status reports it (a dropped :egress made the agent
  read allow-domains nil even when the dnsmasq allow-list was live)."
  [sandbox]
  (let [s @(:state sandbox)
        v (:vm s)]
    (status/status-map (:busy s)
                       (when v {:ip (:ip v) :tap (:tap v) :egress @(:egress v)
                                ;; the guest's libkrun allocation as it was booted:
                                ;; the VM record carries the start! opts
                                :memory-mib (some-> v :opts :memory-mib)
                                :cpus (some-> v :opts :cpus)}))))

;; -- snapshot (the sandbox owns suspend/resume; the pool layer just manages N) --

(defn- vm-of [sandbox]
  (:vm @(:state sandbox)))

(defn- snapshot-template
  "A VM-shaped map (image + cache-dir + arch) for snapshot ops that touch the
  cached base, not the running VM — restore/list/delete work on a stopped sandbox."
  [sandbox]
  (let [opts (:opts sandbox)]
    {:image (:image opts)
     :cache-dir (:cache-dir opts)
     :opts {:arch (:arch opts)}}))

(defn save-snapshot!
  "Save a named snapshot of the sandbox VM's rootfs (VM must be running)."
  [sandbox name]
  (vm/save-snapshot! (vm-of sandbox) name))

(defn list-snapshots
  "List the sandbox's saved snapshot names."
  [sandbox]
  (vm/list-snapshots (snapshot-template sandbox)))

(defn restore-snapshot!
  "Restore a named snapshot over the cached base (takes effect next start!);
  the VM must be stopped."
  [sandbox name]
  (vm/restore-snapshot! (snapshot-template sandbox) name))

(defn delete-snapshot!
  "Delete a named snapshot."
  [sandbox name]
  (vm/delete-snapshot! (snapshot-template sandbox) name))

;; -- deprecated "pool" aliases ------------------------------------------------
;; A sandbox is one VM; "pool" now names the multi-VM management layer
;; (faraday.pool). These keep older callers working during the rename.
(def make-pool "deprecated — use make-sandbox" make-sandbox)
(def pool-exec "deprecated — use exec" exec)
(def pool-exec! "deprecated — use exec!" exec!)
(def close-pool! "deprecated — use close!" close!)
(def pool-add-egress! "deprecated — use add-egress!" add-egress!)
(def pool-warm! "deprecated — use warm!" warm!)
(def pool-info "deprecated — use status" status)
(defmacro with-pooled
  "deprecated — use with-sandbox"
  [vm-sym sandbox & body]
  `(with-sandbox [~vm-sym ~sandbox] ~@body))
