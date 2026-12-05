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
                 :egress))))

(deftest status-map-cold-has-no-egress
  (is (= {:warm? false :busy? false} (s/status-map false nil))))
