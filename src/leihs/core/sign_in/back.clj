(ns leihs.core.sign-in.back
  (:refer-clojure :exclude [keyword])
  (:require
   [clojure.string]
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [leihs.core.anti-csrf.back :refer [anti-csrf-props]]
   [leihs.core.auth.session :as session]
   [leihs.core.core :refer [keyword presence]]
   [leihs.core.locale :as locale]
   [leihs.core.redirects :refer [redirect-target]]
   [leihs.core.remote-navbar.shared :refer [navbar-props]]
   [leihs.core.routing.back :refer [string-param]]
   [leihs.core.sign-in-sign-out.shared :refer [auth-system-user-base-query
                                               merge-identify-user]]
   [leihs.core.sign-in.external-authentication.back :refer [ext-auth-system-token-url]]
   [leihs.core.sign-in.password-authentication.core :refer [password-checked-user
                                                            password-sign-in-user]]
   [leihs.core.sign-in.simple-login :as simple-login]
   [leihs.core.sign-in.totp :as totp]
   [next.jdbc.sql :refer [query] :rename {query jdbc-query}]
   [ring.util.response :refer [redirect]]
   [taoensso.timbre :refer [debug error info spy warn]]))

; The auth systems end up in the props of the sign-in page and thus in the
; browser of anybody: never select more than these columns, in particular
; not the keys.
(def auth-system-public-columns
  [:authentication_systems.id
   :authentication_systems.type
   :authentication_systems.name
   :authentication_systems.description
   :authentication_systems.external_sign_in_url])

(defn auth-system-query [user-id]
  (-> auth-system-user-base-query
      (#(apply sql/select % auth-system-public-columns))
      (sql/where [:= :users.id user-id])
      sql-format))

(defn auth-systems-for-user [tx {user-id :id}]
  (if-not user-id
    []
    (->> user-id
         auth-system-query
         (jdbc-query tx))))

(defn pwd-auth-system [tx]
  (-> (sql/select :*)
      (sql/from :authentication_systems)
      (sql/where [:= :type "password"])
      sql-format
      (->> (jdbc-query tx))
      first))

(defn user-with-unique-id [tx user-unique-id]
  (-> (sql/select :*)
      (sql/from :users)
      (merge-identify-user user-unique-id)
      sql-format
      (->> (jdbc-query tx))
      first))

(def sign-in-page-renderer* (atom nil))
(defn use-sign-in-page-renderer [renderer]
  (reset! sign-in-page-renderer* renderer))

(defn render-sign-in-page
  ([user-param user request] (render-sign-in-page user-param user request {}))
  ([user-param
    user
    {:keys [tx pwd-auth-system-enabled] :as request}
    {auth-systems :authSystems :as extra-props}]
   (let [user-password (some #(-> % :type (= "password")) auth-systems)
         sign-in-page-params
         (merge-with into
                     {:navbar (navbar-props request),
                      :authFlow {:user user-param,
                                 :showPasswordSection (-> user-password nil? not)
                                 :passwordButtonText (if user-password
                                                       "password_forgot_button_text"
                                                       "password_create_button_text")
                                 :passwordLink "/forgot-password"}}
                     (anti-csrf-props request)
                     extra-props)]
     (debug 'sign-in-page-params sign-in-page-params)
     (if (some? @sign-in-page-renderer*)
       (@sign-in-page-renderer* sign-in-page-params)
       (simple-login/sign-in-view sign-in-page-params)))))

(defn render-sign-in-page-for-invalid-user [user-param user request]
  (render-sign-in-page
   user-param
   user
   request
   {:flashMessages [{:messageID "sign_in_invalid_user_flash_message"
                     :level "error"}]}))

(defn sign-up-auth-systems [tx user-email]
  (->> (-> (apply sql/select auth-system-public-columns)
           (sql/from :authentication_systems)
           (sql/where [:<> :authentication_systems.sign_up_email_match nil])
           (sql/where [(keyword "~*") user-email :authentication_systems.sign_up_email_match])
           (sql-format))
       (jdbc-query tx)))

(defn render-sign-in [user-unique-id
                      user
                      auth-systems
                      {tx :tx settings :settings :as request}]
  (let [return-to (string-param request :return-to)
        render-sign-in-page-fn #(render-sign-in-page
                                 user-unique-id
                                 user
                                 request
                                 {:authSystems auth-systems
                                  :authFlow {:returnTo return-to}})]
    (if (and (= (count auth-systems) 1)
             (not (:password_sign_in_enabled user)))
      (let [auth-system (first auth-systems)]
        (if (= (:type auth-system) "external")

          (render-sign-in-page-fn)))
      (render-sign-in-page-fn))))

(defn sign-in-redirect
  [auth-system user-unique-id {tx :tx settings :settings :as request}]
  (redirect (ext-auth-system-token-url tx
                                       user-unique-id
                                       (:id auth-system)
                                       settings)))

(defn handle-first-step
  "Try to find a user account from the user param, then find all the availabe auth systems.
   1. If there is no user given, render initial page again.
   2. - If user does not exist or
      - user's account is disabled or
      - has no auth systems and his password sign in is disabled or
      - has no auth systems, his password sign in is enabled, but he doesn't have email nor password
      => show error
   3. If there is only an external auth system and password sign is is disabled, redirect to it.
   4. Otherwise show a form with all auth systems."
  [{tx :tx :as request}]
  (let [user-param (string-param request :user)
        return-to (string-param request :return-to)
        user-unique-id (presence user-param)
        user (user-with-unique-id tx user-unique-id)
        user-auth-systems (auth-systems-for-user tx user)
        sign-up-auth-systems (->> (sign-up-auth-systems tx user-unique-id)
                                  (filter (fn [sign-up-auth-system]
                                            (if (some #(= (:id sign-up-auth-system) %) (map :id user-auth-systems))
                                              false
                                              true))))
        all-available-auth-systems (concat user-auth-systems sign-up-auth-systems)
        with-default-response #(if (:status %) % {:status 200,
                                                  :headers {"Content-Type" "text/html"}
                                                  :body %})]

    (debug 'user user 'user-auth-systems user-auth-systems 'sign-up-auth-systems sign-up-auth-systems)

    (with-default-response
      (cond

      ; there is not even an login/e-mail/org-id
        (nil? user-unique-id) (render-sign-in-page user-unique-id
                                                   user
                                                   request
                                                   {:authFlow {:returnTo return-to}})

      ; no user found and no sign-up-auth-systems
        (and (not user)
             (empty? sign-up-auth-systems)) (render-sign-in-page-for-invalid-user
                                             user-unique-id
                                             user
                                             request)

      ; no user but at least one matching sing up system
        (and (not user)
             (not-empty sign-up-auth-systems)) (render-sign-in-page
                                                user-unique-id
                                                user
                                                request
                                                {:authSystems sign-up-auth-systems})

      ; we have a matching user for all the remaining cases

      ; the user is not enabled
        (-> user :account_enabled not) (render-sign-in-page-for-invalid-user
                                        user-unique-id
                                        user
                                        request)

      ; the user is enabled but there no available sign-in or sign-up systems and
      ; his password sign in is not enabled or it is enabled but he doesn't have an email
        (and (empty? user-auth-systems)
             (empty? sign-up-auth-systems)
             (or (-> user :password_sign_in_enabled not)
                 (and (-> user :password_sign_in_enabled)
                      (-> user :email not))))

        (render-sign-in-page-for-invalid-user user-unique-id user request)

      ; the single available auth system is external and the user can not reset the password
        (and (= 1 (count all-available-auth-systems))
             (= (-> all-available-auth-systems first :type) "external")
             (not (:password_sign_in_enabled user))) (sign-in-redirect
                                                      (first all-available-auth-systems)
                                                      user-unique-id
                                                      request)

      ; else continue with sign-in / sign-up
        :else (render-sign-in user-unique-id
                              user
                              all-available-auth-systems
                              (assoc request
                                     :pwd-auth-system-enabled
                                     (:enabled (pwd-auth-system tx))))))))

(defn create-error-response [user-param request]
  {:status 401,
   :headers {"Content-Type" "text/html"},
   :body (render-sign-in-page
          user-param
          nil
          request
          {:authFlow {:returnTo (string-param request :return-to)}
           :flashMessages [{:messageID "sign_in_wrong_password_flash_message"
                            :level "error"}]})})

(defn- json-request? [request]
  (= (-> request :accept :mime) :json))

(defn- sign-in-success-response
  "Creates the session, sets the cookie and redirects."
  [user return-to {tx :tx settings :settings :as request}]
  (let [user-session (session/create-user-session
                      user
                      leihs.core.constants/PASSWORD_AUTHENTICATION_SYSTEM_ID
                      request)
        location (or (presence return-to) (redirect-target tx user))
        cookies {:cookies {leihs.core.constants/USER_SESSION_COOKIE_NAME
                           {:value (:token user-session),
                            :http-only true,
                            :max-age (* 10 356 24 60 60),
                            :path "/",
                            :secure (:sessions_force_secure settings)}}}
        response (if (json-request? request)
                   (merge {:status 200, :body {:location location}} cookies)
                   (merge {:status 302, :headers {"Location" location}} cookies))]
    (locale/setup-language-after-sign-in request response user)))

;;; second factor (TOTP) ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def totp-error-messages
  {:mismatch {:status 401
              :message "Code mismatch"
              :message-id "sign_in_totp_code_mismatch_flash_message"}
   :locked {:status 429
            :message "Too many failed attempts"
            :message-id "sign_in_totp_locked_flash_message"}
   :expired {:status 401
             :message "Sign-in expired"
             :message-id "sign_in_totp_expired_flash_message"}
   :unreadable {:status 500
                :message "Second factor unreadable, contact support"
                :message-id "sign_in_totp_unreadable_flash_message"}
   :not-configured {:status 422
                    :message "TOTP is not configured"
                    :message-id "sign_in_totp_expired_flash_message"}})

(defn- second-factor-response
  "Asks for the TOTP code, or shows the TOTP setup; no session yet."
  [status user-param return-to
   {:keys [kind token secret otpauth_uri qr_code]} flash-messages request]
  (if (json-request? request)
    {:status status
     :body (cond-> {:second_factor kind :token token}
             secret (assoc :secret secret :otpauth_uri otpauth_uri :qr_code qr_code)
             (seq flash-messages) (assoc :message (-> flash-messages first :message)))}
    {:status status
     :headers {"Content-Type" "text/html"}
     :body (render-sign-in-page
            user-param nil request
            {:authFlow {:returnTo return-to
                        :secondFactor {:kind kind
                                       :token token
                                       :secret secret
                                       :qrCode qr_code}}
             :flashMessages (mapv #(select-keys % [:messageID :level]) flash-messages)})}))

(defn handle-totp-step
  "Validates the code sent with the pending sign-in token of the password step.
  On success, set cookie and redirect; a wrong code can be tried again,
  any other error leads back to the first step."
  [{tx :tx, {user-param :user, token :token, code :code,
             return-to :return-to} :form-params-raw,
    :as request}]
  (let [{:keys [user-id error second-factor]} (totp/verify-code token code tx)
        user (some-> user-id (password-sign-in-user :tx tx))
        error (or error (when-not user :expired))]
    (if-not error
      (sign-in-success-response user return-to request)
      (let [{:keys [status message message-id]} (totp-error-messages error)
            flash-messages [{:messageID message-id :level "error" :message message}]]
        (cond
          second-factor (second-factor-response status user-param return-to
                                                second-factor flash-messages request)
          (json-request? request) {:status status :body {:message message}}
          :else {:status status
                 :headers {"Content-Type" "text/html"}
                 :body (render-sign-in-page
                        user-param nil request
                        {:authFlow {:returnTo return-to}
                         :flashMessages [{:messageID message-id :level "error"}]})})))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn handle-second-step
  "validate given user and password params.
  on success, set cookie and redirect, otherwise render page again with error.
  If a second factor is required for the user there is no session yet: the
  page asks for the TOTP code (or shows the TOTP setup), see handle-totp-step.
  param `invisible-pw` signals that password has been autofilled,
  in which case an error is ignored and it is handled like first step"
  [{tx :tx, {user-param :user,
             password :password,
             invisible-pw :invisible-password,
             return-to :return-to,
             :as form-params} :form-params-raw,
    :as request}]
  (if-let [user (password-checked-user user-param password)]
    (if (totp/required? (:id user) tx)
      (second-factor-response 200 user-param return-to
                              (totp/second-factor (:id user) tx) [] request)
      (sign-in-success-response user return-to request))
    (if (not (nil? invisible-pw))
      (handle-first-step request)
      (create-error-response user-param request))))

(defn sign-in-get
  [{tx :tx :as request}]
  (if-let [user (:authenticated-entity request)]
    ; shortcut: if already signed in, skip everything but redirect like succcess
    (redirect (or (string-param request :return-to) (redirect-target tx user)))
    (handle-first-step request)))

(defn sign-in-post
  [{tx :tx,
    {user-param :user, password :password
     return-to :return-to token :token} :form-params-raw,
    :as request}]
  ; shortcut: if already signed in, skip everything but redirect like succcess
  (if-let [user (:authenticated-entity request)]
    (redirect (or (presence return-to) (redirect-target tx user)))
    (cond
      ; the code step following the password when a second factor is required
      (presence token) (handle-totp-step request)
      ; if no user or password was entered handle like step 1; the form of
      ; the first step can include an empty password field
      (or (empty? user-param) (empty? password)) (handle-first-step request)
      :else (handle-second-step request))))

(defn routes [request]
  (case (:request-method request)
    :get (sign-in-get request)
    :post (sign-in-post request)))

;#### debug ###################################################################
;(debug/debug-ns *ns*)
