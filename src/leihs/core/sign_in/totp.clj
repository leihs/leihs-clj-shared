(ns leihs.core.sign-in.totp
  "TOTP second factor (RFC 6238: SHA-1, 6 digits, 30 s steps) for password
  sign-in. The per-user secrets must be readable to verify codes, so they are
  stored AES-GCM encrypted with a key derived from --totp-secret, which comes
  from the deploy configuration and not from the database.

  Only a service which calls init with a secret asks for a second factor; in
  production that is the my service, the only one serving /sign-in."
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.string :as string]
   [environ.core :refer [env]]
   [honey.sql :refer [format] :rename {format sql-format}]
   [honey.sql.helpers :as sql]
   [leihs.core.core :refer [presence]]
   [leihs.core.db :as db]
   [next.jdbc :as jdbc]
   [taoensso.timbre :refer [debug error info]])
  (:import
   [com.google.zxing BarcodeFormat EncodeHintType]
   [com.google.zxing.common BitMatrix]
   [com.google.zxing.qrcode QRCodeWriter]
   [com.google.zxing.qrcode.decoder ErrorCorrectionLevel]
   [java.net URLEncoder]
   [java.nio ByteBuffer]
   [java.nio.charset StandardCharsets]
   [java.security MessageDigest SecureRandom]
   [java.util Base64 UUID]
   [javax.crypto Cipher Mac]
   [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(def ISSUER "leihs")
(def STEP_SECONDS 30)
(def MAX_FAILED_ATTEMPTS 5)
(def LOCK_MINUTES 15)
(def PENDING_SIGN_IN_SECONDS 300)

;;; config ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def cli-options
  [[nil "--totp-secret TOTP_SECRET"
    "Secret the TOTP secrets are encrypted with; the same on all instances sharing a database"
    :default (some-> :totp-secret env presence)]
   [nil "--totp-required-for TOTP_REQUIRED_FOR"
    "Who must use TOTP when signing in with a password: none, admins or all"
    :default (or (some-> :totp-required-for env presence) "none")
    :validate [#{"none" "admins" "all"} "Must be one of none, admins, all"]]])

(defonce config* (atom nil))

(defn- sha256 ^bytes [^String s]
  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8)))

(defn init [{secret :totp-secret required-for :totp-required-for
             :or {required-for "none"}}]
  (when (and (not= "none" required-for) (not (presence secret)))
    (throw (ex-info "--totp-required-for requires --totp-secret" {})))
  (reset! config* (when (presence secret)
                    {:required-for (keyword required-for)
                     :encryption-key (sha256 (str "leihs-totp-encryption:" secret))
                     :signing-key (sha256 (str "leihs-totp-signing:" secret))}))
  (info "TOTP" (if @config*
                 (str "configured, required for: " required-for)
                 "not configured")))

;;; crypto ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private random (SecureRandom.))

(defn- random-bytes ^bytes [n]
  (let [bs (byte-array n)] (.nextBytes ^SecureRandom random bs) bs))

(defn- aes-gcm-cipher ^Cipher [mode ^bytes iv ^String user-id]
  (doto (Cipher/getInstance "AES/GCM/NoPadding")
    (.init (int mode)
           (SecretKeySpec. ^bytes (:encryption-key @config*) "AES")
           (GCMParameterSpec. 128 iv))
    ; binds the ciphertext to the user, rows can't be moved to another user
    (.updateAAD (.getBytes user-id StandardCharsets/UTF_8))))

(defn encrypt-secret [^bytes secret user-id]
  (let [iv (random-bytes 12)
        ciphertext (.doFinal (aes-gcm-cipher Cipher/ENCRYPT_MODE iv (str user-id)) secret)]
    (.encodeToString (Base64/getEncoder)
                     (byte-array (concat iv ciphertext)))))

(defn decrypt-secret ^bytes [^String encrypted user-id]
  (let [bs (.decode (Base64/getDecoder) encrypted)
        iv (java.util.Arrays/copyOfRange bs 0 12)
        ciphertext (java.util.Arrays/copyOfRange bs 12 (alength bs))]
    (.doFinal (aes-gcm-cipher Cipher/DECRYPT_MODE iv (str user-id)) ciphertext)))

;;; codes ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn code-at
  "HOTP value (RFC 4226) of the 6-digit code for the given time step."
  [^bytes secret step]
  (let [mac (doto (Mac/getInstance "HmacSHA1")
              (.init (SecretKeySpec. secret "HmacSHA1")))
        h (.doFinal mac (.array (.putLong (ByteBuffer/allocate 8) (long step))))
        offset (bit-and (aget h 19) 0x0f)
        value (bit-or (bit-shift-left (bit-and (aget h offset) 0x7f) 24)
                      (bit-shift-left (bit-and (aget h (+ offset 1)) 0xff) 16)
                      (bit-shift-left (bit-and (aget h (+ offset 2)) 0xff) 8)
                      (bit-and (aget h (+ offset 3)) 0xff))]
    (clojure.core/format "%06d" (mod value 1000000))))

(defn current-step []
  (quot (System/currentTimeMillis) (* 1000 STEP_SECONDS)))

(defn matching-step
  "The time step (now, or one step before or after) whose code equals code."
  [secret code]
  (let [code-bytes (.getBytes (str code) StandardCharsets/UTF_8)
        now (current-step)]
    (some (fn [step]
            (when (MessageDigest/isEqual
                   code-bytes (.getBytes ^String (code-at secret step) StandardCharsets/UTF_8))
              step))
          [(dec now) now (inc now)])))

(def ^:private base32-alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")

(defn base32
  "RFC 4648 base32 without padding, as authenticator apps expect it."
  [^bytes bs]
  (let [bits (apply str (map #(subs (Integer/toBinaryString (+ 256 (bit-and % 0xff))) 1) bs))
        bits (str bits (apply str (repeat (mod (- 5 (mod (count bits) 5)) 5) "0")))]
    (apply str (map #(nth base32-alphabet (Integer/parseInt (apply str %) 2))
                    (partition 5 bits)))))

;;; setup data ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- url-encode [s]
  (string/replace (URLEncoder/encode (str s) "UTF-8") "+" "%20"))

(defn otpauth-uri [secret-base32 account]
  (str "otpauth://totp/" (url-encode ISSUER) ":" (url-encode account)
       "?secret=" secret-base32 "&issuer=" (url-encode ISSUER)
       "&algorithm=SHA1&digits=6&period=" STEP_SECONDS))

(defn qr-code-data-uri [^String text]
  (let [^BitMatrix m (.encode (QRCodeWriter.) text BarcodeFormat/QR_CODE 0 0
                              {EncodeHintType/ERROR_CORRECTION ErrorCorrectionLevel/M
                               EncodeHintType/MARGIN (int 2)})
        w (.getWidth m)
        h (.getHeight m)
        path (string/join (for [y (range h) x (range w) :when (.get m x y)]
                            (str "M" x "," y "h1v1h-1z")))
        svg (str "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " w " " h "\""
                 " shape-rendering=\"crispEdges\">"
                 "<rect width=\"100%\" height=\"100%\" fill=\"#fff\"/>"
                 "<path fill=\"#000\" d=\"" path "\"/></svg>")]
    (str "data:image/svg+xml;base64,"
         (.encodeToString (Base64/getEncoder) (.getBytes svg StandardCharsets/UTF_8)))))

;;; pending sign-in token ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- pending-token [user-id]
  (jwt/sign {:user_id (str user-id)
             :purpose "totp"
             :exp (+ (quot (System/currentTimeMillis) 1000) PENDING_SIGN_IN_SECONDS)}
            (:signing-key @config*) {:alg :hs256}))

(defn- unsign-pending-token [token]
  (try (let [claims (jwt/unsign token (:signing-key @config*) {:alg :hs256})]
         (when (= "totp" (:purpose claims)) claims))
       (catch Exception e
         (debug "invalid pending sign-in token" (.getMessage e))
         nil)))

;;; db ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- execute-one! [tx query]
  (jdbc/execute-one! tx (sql-format query) db/builder-fn-options))

(defn- totp-row [user-id tx]
  (execute-one! tx (-> (sql/select :* [[:coalesce [:> :locked_until [:now]] false] :locked])
                       (sql/from :user_totps)
                       (sql/where [:= :user_id user-id]))))

(defn- user-row
  "The user, as long as the account may still sign in with a password."
  [user-id tx]
  (execute-one! tx (-> (sql/select :id :email :login :is_admin)
                       (sql/from :users)
                       (sql/where [:= :id user-id])
                       (sql/where [:= :account_enabled true])
                       (sql/where [:= :password_sign_in_enabled true]))))

(defn- account-name [{:keys [email login]}]
  (or (presence email) login))

(defn- record-failure!
  "Counts a wrong code. Uses its own transaction: the request's transaction is
  rolled back because the response is an error."
  [user-id]
  (execute-one!
   (db/get-ds)
   (-> (sql/update :user_totps)
       (sql/set {:failed_attempts [:case [:>= [:+ :failed_attempts 1] MAX_FAILED_ATTEMPTS] 0
                                   :else [:+ :failed_attempts 1]]
                 :locked_until [:case [:>= [:+ :failed_attempts 1] MAX_FAILED_ATTEMPTS]
                                [:raw (str "now() + interval '" LOCK_MINUTES " minutes'")]
                                :else :locked_until]})
       (sql/where [:= :user_id user-id]))))

(defn- record-success!
  "Marks step as used; false if it (or a later step) was used already."
  [user-id step tx]
  (-> (execute-one!
       tx
       (-> (sql/update :user_totps)
           (sql/set {:last_used_step step
                     :failed_attempts 0
                     :locked_until nil
                     :confirmed_at [:coalesce :confirmed_at [:now]]})
           (sql/where [:= :user_id user-id]
                      [:or [:= :last_used_step nil] [:< :last_used_step step]])))
      :next.jdbc/update-count
      (= 1)))

;;; sign-in steps ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn required?
  "Whether the user must pass a second factor after the password. Admins are
  the users with is_admin; that includes the system admins."
  [user-id tx]
  (case (:required-for @config*)
    :all true
    :admins (boolean (:is_admin (user-row user-id tx)))
    false))

(defn- setup-data [secret user token]
  (let [secret-base32 (base32 secret)
        uri (otpauth-uri secret-base32 (account-name user))]
    {:kind "totp_setup" :token token
     :secret secret-base32 :otpauth_uri uri
     :qr_code (qr-code-data-uri uri)}))

(defn second-factor
  "What to ask for after a correct password when TOTP is required: the code,
  or the setup if the user has no confirmed TOTP yet. Starting the setup
  replaces an unconfirmed secret."
  [user-id tx]
  (let [row (totp-row user-id tx)
        token (pending-token user-id)]
    (if (:confirmed_at row)
      {:kind "totp" :token token}
      (let [secret (random-bytes 20)]
        (execute-one! tx (-> (sql/delete-from :user_totps)
                             (sql/where [:= :user_id user-id])))
        (execute-one! tx (-> (sql/insert-into :user_totps)
                             (sql/values [{:user_id user-id
                                           :secret_encrypted (encrypt-secret secret user-id)}])))
        (setup-data secret (user-row user-id tx) token)))))

(defn- decrypted-secret [row user-id]
  (try (decrypt-secret (:secret_encrypted row) user-id)
       (catch Exception e
         (error "TOTP secret can't be decrypted, check --totp-secret; user:"
                user-id (.getMessage e))
         nil)))

(defn verify-code
  "The code step. Returns {:user-id id} if the code is valid, otherwise
  {:error e} with e one of :not-configured, :expired, :locked, :unreadable or
  :mismatch. A mismatch includes :second-factor to ask again; during the setup
  that is the same secret, so the app the user has just set up stays valid."
  [token code tx]
  (if-not @config*
    {:error :not-configured}
    (if-let [{user-id-str :user_id} (unsign-pending-token token)]
      (let [user-id (UUID/fromString user-id-str)
            user (user-row user-id tx)
            row (totp-row user-id tx)
            code (some-> code str (string/replace #"\s" ""))]
        (cond
          (not (and user row)) {:error :expired}
          (:locked row) {:error :locked}
          :else
          (if-let [secret (decrypted-secret row user-id)]
            (let [step (and code (re-matches #"\d{6}" code) (matching-step secret code))]
              (if (and step (record-success! user-id step tx))
                {:user-id user-id}
                (do (record-failure! user-id)
                    {:error :mismatch
                     :second-factor (if (:confirmed_at row)
                                      {:kind "totp" :token token}
                                      (setup-data secret user token))})))
            {:error :unreadable})))
      {:error :expired})))
