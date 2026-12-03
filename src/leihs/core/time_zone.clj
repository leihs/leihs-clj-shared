(ns leihs.core.time-zone
  (:require
   [clojure.core.memoize :as memoize]
   [java-time :as t]
   [leihs.core.settings :refer [settings]]
   [taoensso.timbre :refer [warn]])
  (:import
   [java.time ZoneId]))

(defn- zone-id* [zone-name]
  (try
    (ZoneId/of zone-name)
    (catch Exception _
      (warn "Unknown time zone, falling back to UTC:" zone-name)
      (ZoneId/of "UTC"))))

(def zone-id
  "ZoneId for an IANA zone name, UTC if unknown."
  (memoize/lru zone-id* :lru/threshold 16))

(defn today-in [zone-name instant]
  (t/local-date instant (zone-id zone-name)))

(defn today
  "Current date in the time zone of the settings."
  [tx]
  (-> (settings tx [:time_zone])
      :time_zone
      (today-in (t/instant))))
