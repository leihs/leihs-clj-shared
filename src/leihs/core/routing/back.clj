(ns leihs.core.routing.back
  (:refer-clojure :exclude [str keyword])
  (:require
   [bidi.bidi :as bidi]
   [honey.sql.helpers :as sql]
   [leihs.core.core :refer [keyword presence]]
   [leihs.core.defaults :as defaults]
   [leihs.core.json :as json]
   [leihs.core.json-protocol]
   [leihs.core.url.core :as url]))

;;; resolving by handler ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def resolve-table* (atom nil))

(def paths* (atom nil))

(defn dispatch-to-handler [request]
  (if-let [handler (:handler request)]
    (handler request)
    (throw
     (ex-info
      "There is no handler for this resource and the accepted content type."
      {:status 404}))))

(defn wrap-resolve-handler
  ([handler]
   (wrap-resolve-handler handler nil))
  ([handler fallback-handler]
   (fn [request]
     (let [path (or (-> request :path-info presence)
                    (-> request :uri presence))
           paths @paths*
           {route-params :route-params
            handler-key :handler} (bidi/match-pair
                                   paths {:remainder path :route paths})
           handler-fn (-> @resolve-table*
                          (get handler-key)
                          (#(cond (map? %) (:handler %)
                                  (and (nil? %) fallback-handler) fallback-handler
                                  :else %)))
           request (assoc request :route-params route-params
                          :handler-key handler-key
                          :handler handler-fn)
           resp (or  (handler request) {})]
       (if (and (not handler-key) (-> resp :status not))
         (assoc resp :status 404)
         resp)))))

;;; canonicalize request map ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- contains-map? [x]
  (boolean (some map? (tree-seq coll? seq x))))

(defn parse-param-value
  "Parses the value of a query or form parameter as JSON, which gives numbers,
  booleans, nil and arrays of those. A value which is, or contains, a JSON
  object is never parsed and stays the string it was sent as: parameters
  are used as values in queries and a map is not a value there."
  [v]
  (let [parsed (json/try-parse-json v)]
    (if (contains-map? parsed) v parsed)))

(defn- canonicalize-params-map
  [params & {:keys [parse-json?]
             :or {parse-json? true}}]
  (if-not (map? params)
    params
    (->> params
         (map (fn [[k v]]
                [(keyword k)
                 (if parse-json? (parse-param-value v) v)]))
         (into {}))))

(defn string-param
  "The parameter k of the request exactly as it was sent, or nil if it was
  not sent, sent more than once, or blank. For everything which is text by
  nature like a login, an e-mail address, a token or a password."
  [request k]
  (let [v (get-in request [:params-raw k])]
    (when (and (string? v) (not (clojure.string/blank? v)))
      v)))

(defn wrap-canonicalize-params-maps [handler]
  (fn [request]
    (handler (-> request
                 (assoc :params-raw
                        (-> request :params
                            (canonicalize-params-map :parse-json? false)))
                 (assoc :query-params-raw
                        (-> request :query-params
                            (canonicalize-params-map :parse-json? false)))
                 (assoc :form-params-raw
                        (-> request :form-params
                            (canonicalize-params-map :parse-json? false)))
                 (update-in [:params] canonicalize-params-map)
                 (update-in [:query-params] canonicalize-params-map)
                 (update-in [:form-params] canonicalize-params-map)
                 (update-in [:route-params] #(-> %
                                                 (canonicalize-params-map :parse-json? false)
                                                 url/decode-keys))))))

;;; misc helpers ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn wrap-add-vary-header [handler]
  "should be used if content varies based on `Accept` header, e.g. if using `ring.middleware.accept`"
  (fn [request]
    (let [response (handler request)]
      (assoc-in response [:headers "Vary"] "Accept"))))

(defn wrap-empty [handler]
  (fn [request]
    (or (handler request)
        {:status 404})))

;;; pagination ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn set-per-page-and-offset
  ([query {{per-page :per-page page :page} :query-params}]
   (let [per-page (or per-page defaults/PER-PAGE)
         page (or page 1)]
     (when-not per-page (throw (ex-info "DAMN NOT SET per-page" {})))
     (when (or (-> per-page presence not)
               (-> per-page integer? not)
               (> per-page 1000)
               (< per-page 1))
       (throw (ex-info "The query parameter per-page must be present and set to an integer between 1 and 1000."
                       {:status 422})))
     (when (or (-> page presence not)
               (-> page integer? not)
               (< page 0))
       (throw (ex-info "The query parameter page must be present and set to a positive integer."
                       {:status 422}))))
   (set-per-page-and-offset query per-page page))
  ([query per-page page]
   (-> query
       (sql/limit per-page)
       (sql/offset (* per-page (- page 1))))))

;;; default-query-params-mixin ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn mixin-default-query-params [request default-query-params]
  (-> request
      (update-in [:query-params] #(merge default-query-params %))
      (update-in [:query-params-raw] #(merge default-query-params %))))

(defn wrap-mixin-default-query-params [handler default-query-params]
  (fn [request]
    (-> request
        (mixin-default-query-params default-query-params)
        handler)))

;;; init ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn init [paths resolve-table]
  (reset! paths* paths)
  (reset! resolve-table* resolve-table))

;#### debug ###################################################################
;(debug/debug-ns *ns*)
