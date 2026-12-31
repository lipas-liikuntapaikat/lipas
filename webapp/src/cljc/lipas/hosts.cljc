(ns lipas.hosts
  "Which host names are production."
  (:require [clojure.string :as str]))

(def production-hosts
  "Every name production answers to: the names on its TLS certificate.

  Exact names, never a substring or suffix test. `(str/includes? url
  \"lipas.fi\")` also matched test.lipas.fi, so the test environment reported
  itself as production: no test-version notice, PTV links into the real
  national registry instead of its training copy, and unreleased features
  hidden from the people meant to test them.

  A production name missing from this set fails loudly instead: the site shows
  the test-version notice to everyone. Add new production names here."
  #{"lipas.fi"
    "www.lipas.fi"
    "api.lipas.fi"
    "liikuntapaikat.lipas.fi"
    "uimahallit.lipas.fi"
    "jaahallit.lipas.fi"
    "liikuntapaikat.fi"
    "www.liikuntapaikat.fi"})

(defn production-host?
  "True when `host`, a bare host name without scheme or port (the browser's
  `location.hostname`), is one of `production-hosts`. Ignores case and the
  trailing dot of a fully qualified name (`lipas.fi.`), which nginx accepts as
  the same host."
  [host]
  (boolean
    (when (string? host)
      (let [h (str/lower-case host)
            h (cond-> h (str/ends-with? h ".") (subs 0 (dec (count h))))]
        (contains? production-hosts h)))))
