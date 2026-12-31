(ns lipas.hosts-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [lipas.hosts :as hosts]))

(def gen-production-host (gen/elements (sort hosts/production-hosts)))

(def gen-label
  "A DNS label: letters, digits and inner hyphens."
  (gen/fmap (fn [[c s]] (str c (str/replace s #"^-+|-+$" "")))
            (gen/tuple gen/char-alpha
                       (gen/fmap str/join (gen/vector (gen/elements (seq "abcxyz019-")) 0 8)))))

(defn- random-case [s mask]
  (str/join (map (fn [c up?] (if up? (str/upper-case c) (str c))) s (concat mask (repeat false)))))

(defspec production-hosts-match-in-any-case-with-or-without-trailing-dot 100
  (prop/for-all [host gen-production-host
                 mask (gen/vector gen/boolean 0 30)
                 dot? gen/boolean]
                (hosts/production-host? (cond-> (random-case host mask) dot? (str ".")))))

(defspec a-subdomain-of-a-production-host-is-not-production 100
  ;; test.lipas.fi was the real case: a substring test for "lipas.fi" took it
  ;; for production.
  (prop/for-all [host (gen/such-that #(not (contains? hosts/production-hosts %))
                                     (gen/fmap (fn [[l h]] (str l "." h))
                                               (gen/tuple gen-label gen-production-host)))]
                (not (hosts/production-host? host))))

(defspec a-production-host-with-anything-appended-is-not-production 100
  (prop/for-all [host gen-production-host
                 sep (gen/elements ["." "-" ""])
                 label gen-label]
                (not (hosts/production-host? (str host sep label)))))

(deftest non-production-hosts-test
  (testing "the hosts that motivated the exact match"
    (doseq [h ["test.lipas.fi" "api.test.lipas.fi" "lipas-dev.cc.jyu.fi"
               "api.lipas-dev.cc.jyu.fi" "localhost" "127.0.0.1"]]
      (is (false? (hosts/production-host? h)) h)))
  (testing "not a bare host name"
    (doseq [h [nil "" "." "https://lipas.fi" "lipas.fi:443" " lipas.fi" :lipas.fi]]
      (is (false? (hosts/production-host? h)) (pr-str h)))))
