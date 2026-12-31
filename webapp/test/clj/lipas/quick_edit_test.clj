(ns lipas.quick-edit-test
  (:require [clojure.test :refer [deftest is testing]]
            [lipas.backend.core :as core]
            [lipas.quick-edit :as quick-edit]))

(def site
  {:lipas-id 1
   :name "Halli"
   :admin "city-sports"
   :type {:type-code 1120}
   :location {:postal-code "00100"
              :address "Katu 1"
              :city {:city-code 91 :neighborhood "Keskusta"}}
   :renovation-years [2016]})

(defn- row
  "The site as the table shows it."
  [site]
  (let [site (core/compute-renovation-years site)]
    {:lipas-id (:lipas-id site)
     :name (:name site)
     :admin (:admin site)
     :type.type-code (get-in site [:type :type-code])
     :location.postal-code (get-in site [:location :postal-code])
     :location.address (get-in site [:location :address])
     :location.city.city-code (get-in site [:location :city :city-code])
     :renovation-years (:renovation-years site)}))

(defn- shown-years [site]
  (:renovation-years (core/compute-renovation-years site)))

(deftest unchanged-row-test
  (testing "saving a row without changes doesn't change the site"
    (is (= site (quick-edit/apply-edits site (row site))))
    (let [enriched (core/compute-renovation-years (core/compute-renovations site))]
      (is (= enriched (quick-edit/apply-edits enriched (row enriched)))))))

(deftest nested-values-test
  (let [edited (quick-edit/apply-edits site (assoc (row site)
                                                   :location.postal-code "00200"
                                                   :admin "other"
                                                   :name-localized.se "Hallen"))]
    (is (= "00200" (get-in edited [:location :postal-code])))
    (is (= "other" (:admin edited)))
    (is (= "Hallen" (get-in edited [:name-localized :se])))
    (testing "what the table doesn't show stays"
      (is (= "Keskusta" (get-in edited [:location :city :neighborhood]))))
    (testing "renovation years aren't repeated"
      (is (= [2016] (:renovation-years edited))))))

(deftest renovation-years-test
  (let [described {:year 2018 :type "major-renovation" :description {:fi "Katto"}}
        other {:year 2019 :type "other-maintenance"}
        site (assoc site :renovations [described other])
        edit #(quick-edit/apply-edits site (assoc (row site) :renovation-years %))]
    (is (= [2016 2018] (:renovation-years (row site))))

    (testing "a year can be added"
      (let [edited (edit [2016 2018 2020])]
        (is (= [2016 2018 2020] (shown-years edited)))
        (is (some #{described} (:renovations edited)) "descriptions stay")
        (is (some #{other} (:renovations edited)) "other maintenance stays")))

    (testing "a year can be removed, and doesn't come back"
      (is (= [2018] (shown-years (edit [2018]))))
      (is (= [2016] (shown-years (edit '(2016))))))

    (testing "every year can be removed"
      (let [edited (edit nil)]
        (is (nil? (shown-years edited)))
        (is (= [other] (:renovations edited)))))))
