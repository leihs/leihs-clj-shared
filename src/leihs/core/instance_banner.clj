(ns leihs.core.instance-banner
  "Instance banner and noindex markers based on
  `system_and_security_settings.instance_banner_text`."
  (:require
   [clojure.string :as string]
   [hiccup.core :refer [html]]
   [hiccup.util :refer [escape-html raw-string]]))

(def colors
  {"red" "#c00000"
   "orange" "#b54708"
   "green" "#1e7b34"
   "blue" "#0b4f9c"
   "purple" "#6b3fa0"
   "gray" "#555555"})

(defn- background-color [settings]
  (let [c (some-> settings :instance_banner_color string/lower-case)]
    (or (get colors c)
        (when (and c (re-matches #"#[0-9a-f]{6}" c)) c)
        (colors "red"))))

(defn- luminance
  "WCAG relative luminance of a #rrggbb color."
  [hex]
  (->> [1 3 5]
       (map #(/ (Integer/parseInt (subs hex % (+ % 2)) 16) 255.0))
       (map #(if (<= % 0.03928)
               (/ % 12.92)
               (Math/pow (/ (+ % 0.055) 1.055) 2.4)))
       (map * [0.2126 0.7152 0.0722])
       (reduce +)))

(defn- text-color [bg]
  (if (> (luminance bg) 0.179) "#000" "#fff"))

(defn text [settings]
  (some-> settings :instance_banner_text string/trim not-empty))

(defn- escaped-text [settings]
  (some-> settings text escape-html raw-string))

(def ^:private head-html
  (html [:meta {:name "robots" :content "noindex,nofollow"}]
        [:style "@media print { #leihs-instance-banner { display: none; } }"]))

(defn- banner-html [settings]
  (let [bg (background-color settings)]
    (html
     [:div#leihs-instance-banner
      {:role "alert"
       :style {:background-color bg
               :color (text-color bg)
               :font "bold 12px/1.5 sans-serif"
               :text-align "center"
               :padding "2px 10px"
               :position "relative"
               :z-index 10000}}
      (escaped-text settings)])))

(defn- insert-after-tag [html-str tag-re snippet]
  (string/replace-first html-str tag-re
                        #(str (if (vector? %) (first %) %) snippet)))

(defn inject
  "Inserts the noindex meta after <head> and the banner after <body>."
  [html-str settings]
  (-> html-str
      (insert-after-tag #"(?i)<head(\s[^>]*)?>" head-html)
      (insert-after-tag #"(?i)<body(\s[^>]*)?>" (banner-html settings))))

(defn- content-type [headers]
  (some (fn [[k v]]
          (when (= "content-type" (string/lower-case (name k))) (str v)))
        headers))

(defn- html-response? [{:keys [headers body]}]
  (and (string? body)
       (if-let [ct (content-type headers)]
         (string/starts-with? ct "text/html")
         (re-find #"(?i)^\s*<!doctype html" body))))

(defn wrap
  "When a banner is set: injects it into HTML string responses
  and adds `X-Robots-Tag: noindex` to all responses.
  Must run inside `leihs.core.settings/wrap`."
  [handler]
  (fn [request]
    (let [response (handler request)
          settings (:settings request)]
      (if-not (and (map? response) (text settings))
        response
        (cond-> (assoc-in response [:headers "X-Robots-Tag"] "noindex, nofollow")
          (html-response? response) (update :body inject settings))))))
