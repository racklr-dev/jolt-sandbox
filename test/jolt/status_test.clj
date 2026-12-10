;; jolt.sandbox-status-test — the deftest proof for jolt.sandbox.status/status-map.
(ns jolt.sandbox-status-test
  (:require [jolt.sandbox.status :as s]
            [clojure.test :refer [deftest is]]))

(deftest status-map-warm-surfaces-egress
  (is (= {:allow-domains ["github.com"] :allow-ports [80 443]}
         (:egress (s/status-map true
                                {:ip "10.0.0.1" :tap "jolt1"
                                 :egress {:allow-domains ["github.com"] :allow-ports [80 443]}}))))
  (is (= {:warm? true :busy? true :ip "10.0.0.1" :tap "jolt1"}
         (dissoc (s/status-map true
                               {:ip "10.0.0.1" :tap "jolt1" :egress {}})
                 :egress :memory-mib :cpus))))

(deftest status-map-warm-surfaces-the-guest-allocation
  ;; libkrun sets RAM inside boot! and cannot resize, so the allocation a warm VM
  ;; reports is the one it was booted with. An operator who named none reports
  ;; nil — the stack's own default — not a guess from this layer.
  (is (= {:memory-mib 2048 :cpus 3}
         (select-keys (s/status-map true
                                     {:ip "10.0.0.1" :tap "jolt1" :egress {}
                                      :memory-mib 2048 :cpus 3})
                      [:memory-mib :cpus])))
  (is (contains? (s/status-map true {:ip "10.0.0.1" :tap "jolt1" :egress {}})
                 :memory-mib))
  (is (= nil (:memory-mib (s/status-map true {:ip "10.0.0.1" :tap "jolt1" :egress {}})))))

(deftest status-map-cold-has-no-egress
  (is (= {:warm? false :busy? false} (s/status-map false nil))))
