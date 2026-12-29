(ns leihs.core.random
  (:import
   [java.security SecureRandom]))

(def BASE32_CROCKFORD "0123456789ABCDEFGHJKMNPQRSTVWXYZ")

; these strings are used as secrets, e.g. password reset tokens
(defonce ^:private secure-random (SecureRandom.))

(defn base32-crockford-rand-char []
  (nth BASE32_CROCKFORD
       (.nextInt ^SecureRandom secure-random (count BASE32_CROCKFORD))))

(defn base32-crockford-rand-str
  ([] (base32-crockford-rand-str 10))
  ([n]
   (->> (repeatedly base32-crockford-rand-char)
        (take n)
        (apply str))))

(comment
  (base32-crockford-rand-char)
  (base32-crockford-rand-str))
