;; jolt.sandbox.status — the pure half of sandbox status reporting: build the
;; status map from a (busy, vm) pair. Kept pure so writ can check that a warm
;; VM's status surfaces its egress allow-list — a dropped :egress made
;; sandbox_status report allow-domains nil even when the dnsmasq allow-list was
;; live, so the agent could never see the egress was actually configured.
(ns jolt.sandbox.status)

(defn status-map
  "Pure: the sandbox status map. A warm VM (vm non-nil) yields
  {:warm? true :busy? busy :ip :tap :egress}; no VM yields
  {:warm? false :busy? false}. vm carries {:ip :tap :egress} (the resolved
  allow-list, already deref'd)."
  [busy vm]
  (if vm
    {:warm? true :busy? busy :ip (:ip vm) :tap (:tap vm) :egress (:egress vm)}
    {:warm? false :busy? false}))
