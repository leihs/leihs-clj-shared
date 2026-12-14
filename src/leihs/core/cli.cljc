(ns leihs.core.cli
  (:refer-clojure :exclude [str])
  (:require
   [cuerdas.core :as string :refer [kebab snake upper]]
   [leihs.core.core :refer [str]]))

(defn long-opt-for-key [k]
  (str "--" (kebab k) " " (-> k snake upper)))

(defn mask-secrets
  "The options for logging and printing: the values of keys like
  :db-password or :totp-secret are replaced."
  [options]
  (->> options
       (map (fn [[k v]]
              [k (if (and (some? v)
                          (re-find #"(?i)password|secret|token" (name k)))
                   "********"
                   v)]))
       (into (empty options))))
