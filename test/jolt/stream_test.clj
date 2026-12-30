;; jolt-sandbox streaming sessions e2e: a warm sandbox reached through a
;; multiplexed jolt-exec stream session over the vsock tunnel (path b — the
;; guest python3 AF_VSOCK<->TCP bridge, no SSH per exec). E2E needs /dev/kvm
;; and runs under JOLT_SANDBOX_SMOKE (see vsock_test.clj's gating).
;; The daemon binary comes from $JOLT_EXEC_DAEMON or the stream default
;; ~/.cache/jolt-microvm/exec-daemon (jolt build -m jolt.exec.daemon -o ...).
;; Run: JOLT_SANDBOX_SMOKE=1 jolt run test/jolt/stream_test.clj
(ns jolt.sandbox.stream-test
  (:require [jolt.sandbox :as sb]
            [jolt.microvm.stream :as strm]
            [clojure.string :as str]))

(defn- tmp-sock [name]
  (str (System/getProperty "java.io.tmpdir") "/jolt-sb-stream-" name "-"
       (java.util.UUID/randomUUID) ".sock"))

;; -- warm sandbox + :vsock stream session ---------------------------------------
(defn warm-stream
  "Boot a warm sandbox, open ONE stream session over the vsock tunnel and run
  two commands through it — the second proves the session (and the guest
  daemon behind it) survives the first, which is the point of the transport:
  no reconnect, no SSH, per command."
  []
  (let [path (tmp-sock "warm")
        sandbox (sb/make-sandbox {:image "alpine:latest"
                                  :packages ["python3"]
                                  :vsock {:unix-ports [{:port 6200 :path path
                                                        :listen? true}]}
                                  :project-dir (System/getProperty "user.dir")})]
    (try
      (sb/warm! sandbox)
      (sb/with-stream-session [s sandbox {:transport :vsock :vsock-port 6200}]
        (let [r1 (strm/run s ["echo" "stream-one"])]
          (assert (zero? (:exit r1)) (str "run1 exit " (:exit r1) " err " (:stderr r1)))
          (assert (str/includes? (:stdout r1) "stream-one") (str "run1 stdout: " r1)))
        (let [r2 (strm/run s ["/bin/sh" "-c" "echo stream-two"]) ]
          (assert (zero? (:exit r2)) (str "run2 exit " (:exit r2) " err " (:stderr r2)))
          (assert (str/includes? (:stdout r2) "stream-two") (str "run2 stdout: " r2)))
        (println "PASS sandbox warm :vsock stream session (two runs, one session)"))
      (finally
        (sb/close! sandbox)))))

;; -- the sb/stream-run one-shot shape ---------------------------------------------
(defn stream-run-shape
  "sb/stream-run answers the sb/exec shape {:stdout :stderr :exit}."
  []
  (let [path (tmp-sock "onerun")
        sandbox (sb/make-sandbox {:image "alpine:latest"
                                  :packages ["python3"]
                                  :vsock {:unix-ports [{:port 6201 :path path
                                                        :listen? true}]}
                                  :project-dir (System/getProperty "user.dir")})]
    (try
      (let [r (sb/stream-run sandbox ["echo" "via-stream-run"]
                             {:transport :vsock :vsock-port 6201})]
        (assert (zero? (:exit r)) (str "stream-run exit " (:exit r) " err " (:stderr r)))
        (assert (str/includes? (:stdout r) "via-stream-run") (str "stdout: " r))
        (println "PASS sandbox sb/stream-run shape"))
      (finally
        (sb/close! sandbox)))))

(defn -main [& _]
  (warm-stream)
  (stream-run-shape)
  (println "sandbox stream tests: all PASS"))

(when (System/getenv "JOLT_SANDBOX_SMOKE")
  (-main))
