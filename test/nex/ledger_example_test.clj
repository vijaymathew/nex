(ns nex.ledger-example-test
  "examples/ledger says that its core is proved. (Its checks.nex runs in the examples smoke test, but skips
   the database, whose driver is not there.)"
  (:require [clojure.test :refer [deftest is]]
            [nex.verify :as verify]
            [nex.z3 :as z3]))

(deftest the-core-is-proved
  (when (z3/find-z3)
    (let [data (verify/verify-data "examples/ledger/ledger_core.nex" {})]
      (is (zero? (verify/data-exit-status data true)))
      (is (= #{"make" "fee_for" "can_settle" "settle"}
             (set (map (comp :name :routine) (:routines data))))))))
