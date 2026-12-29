(ns leihs.core.language.back
  (:require
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [leihs.core.locale :refer [set-language-cookie]]
   [leihs.core.routing.back :refer [string-param]]
   [next.jdbc :as jdbc]
   [next.jdbc.sql :refer [query update!]]
   [ring.util.response :refer [redirect]]))

(defn- active-language [tx locale]
  (when locale
    (-> (sql/select :*)
        (sql/from :languages)
        (sql/where [:= :locale locale])
        (sql/where [:= :active true])
        sql-format
        (->> (jdbc/execute-one! tx)))))

(defn- switch-to-language
  [{tx :tx
    {referer "referer"} :headers
    authenticated-entity :authenticated-entity
    :as request}
   {locale :locale :as lang}]
  (let [authenticated-user-id (-> authenticated-entity :id)]
    (if authenticated-user-id
      (do
        (assert (= (::jdbc/update-count
                    (update! tx
                             :users
                             {:language_locale locale}
                             ["id = ?" authenticated-user-id]))
                   1))
        (if (= (-> request :accept :mime) :json)
          {:status 200, :body (-> (sql/select :*)
                                  (sql/from :users)
                                  (sql/where [:= :id authenticated-user-id])
                                  sql-format
                                  (->> (query tx))
                                  first)}
          (redirect referer)))
      ; else just redirect and set cookie
      (-> (redirect referer)
          (set-language-cookie lang)))))

(defn switch-language
  "Switches to the language given by the locale parameter, which has to be
  the locale of an active language."
  [{tx :tx :as request}]
  (if-let [lang (active-language tx (string-param request :locale))]
    (switch-to-language request lang)
    {:status 422
     :headers {"Content-Type" "text/plain"}
     :body "The locale parameter is not the locale of an active language."}))

(defn routes [request]
  (case (:request-method request)
    :post (switch-language request)))
