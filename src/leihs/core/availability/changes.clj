(ns leihs.core.availability.changes
  (:require
   [clojure.set :as set]
   [com.rpl.specter :as s]
   [java-time :as t]
   [leihs.core.availability.allocations :as a]
   [leihs.core.availability.pool :as pool]
   [leihs.core.availability.queries :as q]
   [leihs.core.time-zone :as tz]))

(def UTC-ZONE-ID (java.time.ZoneId/of "UTC"))

(defn local-date
  ([] (t/local-date (t/instant) UTC-ZONE-ID))
  ([date]
   (-> date
       t/local-date
       (.atStartOfDay UTC-ZONE-ID)
       .toLocalDate)))

(defn init [entitlements today]
  (let [entitlements-map
        (as-> entitlements <>
          (reduce #(assoc %1 (:entitlement_group_id %2) (:quantity %2)) {} <>)
          (set/rename-keys <> {nil :general})
          (cond-> <> (nil? (:general <>)) (assoc :general 0)))
        initial-group-allocations
        (->> entitlements-map
             (map (fn [e-map]
                    [(first e-map) {:in-quantity (second e-map)
                                    :running-reservations []}]))
             (into {}))]
    {today initial-group-allocations}))

(def replacement-interval (t/months 1))

(defn late? [today reservation]
  (and (= (:status reservation) "signed")
       (-> reservation :returned_date nil?)
       (t/before? (-> reservation :end_date local-date) today)))

(defn next-open-date [pool date]
  (if (not-any? pool pool/workday-days)
    date
    (->> (t/iterate t/plus date (t/days 1))
         (remove #(pool/close-time? % pool))
         first)))

(defn being-maintained-until
  "Extends date by the model's maintenance period counted in open days."
  [pool model date]
  (-> (iterate #(next-open-date pool (t/plus % (t/days 1))) date)
      (nth (:maintenance_period model))))

(defn transfer-buffer-days [reservation pool buffer-key]
  (if (:pickup_location_id reservation)
    (or (get @pool buffer-key) 0)
    0))

(defn get-unavailable-from [today reservation pool]
  (if (:item_id reservation)
    today
    (let [before-pick-up-days (transfer-buffer-days reservation
                                                    pool
                                                    :transfer_buffer_before_pick_up)]
      (t/max (cond-> (local-date (:start_date reservation))
               (pos? before-pick-up-days)
               (pool/step-orders-processing-days before-pick-up-days
                                                 @pool
                                                 t/minus))
             today))))

(defn get-unavailable-until [today reservation model pool]
  (let [date (t/max (if (late? today reservation)
                      (t/plus today replacement-interval)
                      (local-date (:end_date reservation)))
                    today)
        date (cond->> date
               (pos? (or (:maintenance_period model) 0))
               (being-maintained-until @pool model))
        after-drop-off-days (transfer-buffer-days reservation
                                                  pool
                                                  :transfer_buffer_after_drop_off)]
    (cond-> date
      (pos? after-drop-off-days)
      (pool/step-orders-processing-days after-drop-off-days @pool t/plus))))

(defn explode-date-range [start end]
  (->> (t/iterate t/plus start (t/days 1))
       (take-while #(not= % (t/plus end (t/days 1))))))

(defn most-recent-before-or-equal [changes date]
  (let [matching (->> changes
                      keys
                      (filter #(or (= % date) (t/before? % date))))]
    (when (seq matching)
      (apply t/max matching))))

(defn between [changes date1 date2]
  (let [most-recent-date (or (most-recent-before-or-equal changes date1)
                             date1)
        dates-between (set/intersection (set (keys changes))
                                        (set (explode-date-range most-recent-date date2)))]
    (select-keys changes dates-between)))

(defn insert-for-single-date [changes date]
  (if (get changes date)
    changes
    (let [allocs-source-date (most-recent-before-or-equal changes date)
          allocs (get changes allocs-source-date)]
      (assoc changes date allocs))))

(defn insert-for-time-span [changes date1 date2]
  (-> changes
      (insert-for-single-date date1)
      (insert-for-single-date (t/plus date2 (t/days 1)))))

(defn update-allocations [inner-changes allocated-group-id reservation]
  (let [group-alloc-path [s/MAP-VALS (s/submap [allocated-group-id]) s/MAP-VALS]]
    (->> inner-changes
         (s/transform (conj group-alloc-path :in-quantity) #(- % (:quantity reservation)))
         (s/transform (conj group-alloc-path :running-reservations) #(conj % (:id reservation)))
         (into {}))))

(defn update-inner-changes
  [changes date1 date2 reservation inventory-pool-and-model-group-ids]
  (let [inner-changes (between changes date1 date2)
        allocated-group-id (a/get-group-id reservation
                                           inner-changes
                                           inventory-pool-and-model-group-ids)]
    (merge changes
           (update-allocations inner-changes allocated-group-id reservation))))

(defn extend-with
  [changes today reservation model pool inventory-pool-and-model-group-ids]
  (let [unavailable-from (get-unavailable-from today reservation pool)
        unavailable-until (get-unavailable-until today reservation model pool)]
    (-> changes
        (insert-for-time-span unavailable-from unavailable-until)
        (update-inner-changes unavailable-from
                              unavailable-until
                              reservation
                              inventory-pool-and-model-group-ids))))

(defn main
  ([tx model-id pool-id] (main tx model-id pool-id nil))
  ([tx model-id pool-id exclude-res-ids]
   (let [today (tz/today tx)
         model (q/get-model-by-id tx model-id)
         pool (delay (q/get-pool-config tx pool-id))
         running-reservations (q/running-reservations tx
                                                      model-id
                                                      pool-id
                                                      exclude-res-ids
                                                      today)
         entitlements (q/get-entitlements-for-model-and-pool tx model-id pool-id)
         inventory-pool-and-model-group-ids
         (q/get-inventory-pool-and-model-group-ids tx model-id pool-id)
         initial-changes (init entitlements today)]
     (reduce (fn [changes reservation]
               (extend-with changes
                            today
                            reservation
                            model
                            pool
                            inventory-pool-and-model-group-ids))
             initial-changes
             running-reservations))))
