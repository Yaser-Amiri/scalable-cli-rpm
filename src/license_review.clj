(ns license-review
  (:require [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.math BigInteger]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(def baseline-path "license-baseline.edn")
(def required-files #{"sc" "DEPENDENCY_LICENSES.csv" "THIRD_PARTY_NOTICES.md"})

(defn digest
  "Returns the SHA-256 digest of a byte array as a lowercase hex string."
  [bytes]
  (format "%064x" (BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256") bytes))))

(defn file-digest
  "Reads the file at path and returns its SHA-256 digest as a lowercase hex string."
  [path]
  (digest (fs/read-all-bytes path)))

(defn lock-digest
  "Takes a Cargo.lock path and release version, then returns a SHA-256 hex digest
  that ignores the CLI's own version."
  [path version]
  ;; Ignore only the version of the workspace package itself, not any dependency.
  (let [lock (slurp (str path))
        root (re-pattern (str "(?m)^(\\[\\[package\\]\\]\\r?\\nname = \"scalable-cli\"\\r?\\n)version = \""
                              (java.util.regex.Pattern/quote version) "\"(?=\\r?$)"))
        packages (re-seq #"(?ms)^\[\[package\]\]\r?\nname = \"scalable-cli\"\r?\n.*?(?=^\[\[package\]\]|\z)" lock)
        local (remove #(re-find #"(?m)^source\s*=" %) packages)]
    (when-not (and (= 1 (count packages) (count local)) (re-find root (first local)))
      (throw (ex-info "Review required: cannot identify the workspace package in Cargo.lock" {})))
    (digest (.getBytes (str/replace lock root "$1version = \"<upstream-release>\"") StandardCharsets/UTF_8))))

(defn input-file
  "Returns the given path if it points to a nonempty regular file, or throws
  without following symlinks."
  [path]
  (when-not (and (fs/regular-file? path {:nofollow-links true}) (pos? (fs/size path)))
    (throw (ex-info (str "Review required: missing, empty, or invalid input " path) {})))
  path)

(defn license-tree
  "Walks a license directory and returns a sequence of archive-relative path and
  digest pairs using root as the base."
  [root dir]
  (when-not (fs/directory? dir {:nofollow-links true})
    (throw (ex-info (str "Review required: invalid license directory " dir) {})))
  (mapcat (fn [path]
            (if (fs/directory? path {:nofollow-links true})
              (license-tree root path)
              [[(str "archive/" (fs/relativize root path)) (file-digest (input-file path))]]))
          (fs/list-dir dir)))

(defn snapshot
  "Takes a directory of verified inputs and a release map, checks the archive layout,
  and returns an unapproved license baseline map."
  [dir {:keys [tag version filename]}]
  (let [extract (fs/create-dir (fs/path dir "extracted"))
        root (fs/path extract (str/replace filename #"\.tar\.gz$" ""))
        license-dir (fs/path root "third_party_licenses")]
    (shell "tar" "-xzf" (str (fs/path dir filename)) "-C" (str extract) "--no-same-owner" "--no-same-permissions")
    (when-not (and (= [root] (vec (fs/list-dir extract))) (fs/directory? root {:nofollow-links true}))
      (throw (ex-info "Review required: unexpected upstream archive layout" {:tag tag})))
    (let [expected (conj required-files "third_party_licenses")
          actual (set (map fs/file-name (fs/list-dir root)))]
      (when-not (= expected actual)
        (throw (ex-info (str "Review required: upstream archive layout changed: " (pr-str (sort actual))) {:tag tag}))))
    (input-file (fs/path root "sc"))
    (let [licenses (vec (license-tree root license-dir))
          notice (fs/path dir "NOTICE")]
      (when (empty? licenses)
        (throw (ex-info "Review required: upstream third-party license tree is empty" {:tag tag})))
      {:upstream-tag tag
       :license-expression nil
       :inputs (into (sorted-map)
                     (concat [["source/LICENSE" (file-digest (input-file (fs/path dir "LICENSE")))]
                              ["source/Cargo.lock" (lock-digest (input-file (fs/path dir "Cargo.lock")) version)]]
                             (when (fs/exists? notice {:nofollow-links true})
                               [["source/NOTICE" (file-digest (input-file notice))]])
                             (for [name ["DEPENDENCY_LICENSES.csv" "THIRD_PARTY_NOTICES.md"]]
                               [(str "archive/" name) (file-digest (input-file (fs/path root name)))])
                             licenses))})))

(defn approved-expression
  "Compares a release snapshot with the saved baseline and returns the approved RPM
  license expression or throws if review is required."
  [{:keys [upstream-tag inputs]}]
  (let [{reviewed :inputs expression :license-expression reviewed-tag :upstream-tag}
        (when (fs/regular-file? baseline-path) (edn/read-string (slurp baseline-path)))]
    (when-not (and (map? reviewed) (seq reviewed) (string? reviewed-tag) (string? expression)
                   (re-matches #"[A-Za-z0-9][A-Za-z0-9 .()+-]*" expression))
      (throw (ex-info (str "License review required for " upstream-tag ": no approved baseline. Run bb license-review.") {})))
    (when-not (= reviewed inputs)
      (let [paths (sort (into (set (keys reviewed)) (keys inputs)))
            changes (keep (fn [path]
                            (cond
                              (not (contains? reviewed path)) (str "+ " path)
                              (not (contains? inputs path)) (str "- " path)
                              (not= (get reviewed path) (get inputs path)) (str "~ " path)))
                          paths)]
        (throw (ex-info (str "License review required for " upstream-tag " vs " reviewed-tag
                             " (" (count changes) " changed inputs). Run bb license-review.\n"
                             (str/join "\n" (take 15 changes)))
                        {:changes (vec changes)}))))
    expression))
