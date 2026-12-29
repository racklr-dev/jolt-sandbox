;; SPDX-License-Identifier: MPL-2.0
;; Copyright (c) 2025-2026 James A. Munsch and jolt-sandbox contributors

;; jolt-sandbox vsock passthrough. The sandbox layer forwards :vsock straight
;; to jolt-microvm (sb/run -> vm/run-image!, sb/make-sandbox/with-session ->
;; vm/start!), so this proves the passthrough across BOTH sandbox shapes:
;;   one-shot: sb/run with :vsock exposes a host unix socket to the guest;
;;   warm:     a pooled sandbox carries :vsock and an ssh exec reaches it.
;; E2E needs /dev/kvm and runs under JOLT_SANDBOX_SMOKE (see sandbox_test.clj's
;; gating). Run: JOLT_SANDBOX_SMOKE=1 jolt run test/jolt/vsock_test.clj
(ns jolt.sandbox.vsock-test
  (:require [jolt.sandbox :as sb]
            [jolt.ffi :as ffi]
            [clojure.string :as str]))

;; -- host-side unix echo server (libc via jolt.ffi) ----------------------------
(ffi/defcfn c-socket  "socket"  [:int :int :int] :int)
(ffi/defcfn c-bind    "bind"    [:int :pointer :int] :int)
(ffi/defcfn c-listen  "listen"  [:int :int] :int)
(ffi/defcfn c-accept  "accept"  [:int :pointer] :int)
(ffi/defcfn c-read    "read"    [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-write   "write"   [:int :pointer :size_t] :ssize_t)
(ffi/defcfn c-close   "close"   [:int] :int)
(ffi/defcfn c-unlink  "unlink"  [:string] :int)

(def ^:private af-unix 1)
(def ^:private sock-stream 1)
(def ^:private sockaddr-un-len 110)

(defn- sockaddr-un! [path]
  (let [b (.getBytes path "UTF-8")
        p (ffi/alloc sockaddr-un-len)]
    (ffi/write p :uint16 af-unix 0)
    (dotimes [i (alength b)] (ffi/write p :uint8 (aget b i) (+ 2 i)))
    p))

(defn unix-echo-server! [path]
  (let [fd (c-socket af-unix sock-stream 0)]
    (when (neg? fd) (throw (ex-info "socket() failed" {})))
    (let [addr (sockaddr-un! path)]
      (when (neg? (c-bind fd addr sockaddr-un-len))
        (throw (ex-info "bind() failed" {:path path})))
      (when (neg? (c-listen fd 4)) (throw (ex-info "listen() failed" {:path path})))
      (future
        (try
          (loop []
            (let [c (c-accept fd ffi/null)]
              (when (pos? c)
                (let [buf (ffi/alloc 4096)
                      n (c-read c buf 4096)]
                  (when (pos? n)
                    (let [reply (str "echo:" (ffi/read-bytes buf n))
                          rp (ffi/alloc 4096)
                          rn (ffi/write-bytes rp reply)]
                      (c-write c rp rn)))
                  (c-close c))
                (recur))))
          (catch Exception _ nil)))
      {:path path :stop! (fn [] (c-unlink path) (c-close fd))})))

;; -- guest script + shq ---------------------------------------------------------
(def guest-connect-script
  (str "import socket,sys\n"
       "s=socket.socket(socket.AF_VSOCK,socket.SOCK_STREAM)\n"
       "s.connect((2,int(sys.argv[1])))\n"
       "s.sendall(b\"ping-from-guest\")\n"
       "print(\"reply:\"+s.recv(4096).decode(),end=\"\")\n"
       "s.close()\n"))

(defn- shq [s] (str "'" (str/replace s "'" "'\\''") "'"))

(defn- tmp-sock [name]
  (str (System/getProperty "java.io.tmpdir") "/jolt-sb-vsock-" name "-"
       (java.util.UUID/randomUUID) ".sock"))

;; -- e2e: one-shot sb/run with :vsock -------------------------------------------
(defn one-shot []
  (let [path (tmp-sock "oneshot")
        server (unix-echo-server! path)
        r (sb/run {:image "alpine:latest"
                   :packages ["python3"]
                   :cmd ["python3" "-c" guest-connect-script "6100"]
                   :vsock {:unix-ports [{:port 6100 :path path}]}
                   :project-dir (System/getProperty "user.dir")
                   :timeout-ms 300000})]
    (try
      (assert (zero? (:exit r)) (str "sb/run exit " (:exit r) " err " (:stderr r)))
      (assert (str/includes? (:stdout r) "reply:echo:ping-from-guest")
              (str "guest did not get the host echo: " r))
      (println "PASS sandbox one-shot :vsock host->guest")
      (finally (:stop! server)))))

;; -- e2e: warm sandbox carries :vsock -------------------------------------------
(defn warm []
  (let [path (tmp-sock "warm")
        server (unix-echo-server! path)
        sandbox (sb/make-sandbox {:image "alpine:latest"
                                  :packages ["python3"]
                                  :vsock {:unix-ports [{:port 6101 :path path}]}
                                  :project-dir (System/getProperty "user.dir")})]
    (try
      ;; sb/exec is the public warm-session entry point: it checks the warm VM
      ;; out (which carries the :vsock opts), runs the command, returns it warm.
      ;; (with-sandbox's macro expands to the private acquire/release, so it is
      ;; not usable from another namespace.)
      (let [r (sb/exec sandbox (str "python3 -c " (shq guest-connect-script) " 6101")
                       :timeout-ms 300000)]
        (assert (zero? (:exit r)) (str "warm exec exit " (:exit r) " err " (:stderr r)))
        (assert (str/includes? (:stdout r) "reply:echo:ping-from-guest")
                (str "warm guest did not get the echo: " r))
        (println "PASS sandbox warm :vsock host->guest"))
      (finally
        (sb/close! sandbox)
        (:stop! server)))))

(defn -main [& _]
  (one-shot)
  (warm)
  (println "sandbox vsock tests: all PASS"))

(when (System/getenv "JOLT_SANDBOX_SMOKE")
  (-main))
