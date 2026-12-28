(ns lipas.status-test
  (:require [clojure.test :refer [deftest is testing]]
            [lipas.data.status :as status]))

(deftest out-of-service-label-test
  (testing "closed sites have a label in every language"
    (doseq [status status/out-of-service
            locale [:fi :se :en]]
      (is (seq (status/out-of-service-label status locale)))))
  (testing "other statuses have none"
    (doseq [status (conj (remove status/out-of-service (keys status/statuses)) nil)]
      (is (nil? (status/out-of-service-label status :fi))))))
