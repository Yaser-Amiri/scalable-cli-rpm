(ns updater
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :refer [shell]]
            [cheshire.core :as json]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [license-review :as review])
  (:import [java.time OffsetDateTime]
           [java.time.format DateTimeFormatter]
           [java.util Locale]))

(def upstream "ScalableCapital/scalable-cli")
(def project "home:Yaser_Amiri:scalable-cli")
(def package-name "scalable-cli")
(def obs-api "https://api.opensuse.org")
(def version-pattern #"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")
;; Pinned from upstream's release verification documentation. Review rotations manually.
(def minisign-key "RWRKuuSASIzbSYpuU5gdXeTkXirJBl5+XVXLP6E60hBUUKZ5HPIGjV8b")
;; The upstream binary bundles the D-Bus C library, but its notices omit that license.
(def dbus-license "COPYING-dbus")

(defn version-parts
  "Takes a stable X.Y.Z version string and returns its three components as a vector of integers."
  [version]
  (when-not (and version (re-matches version-pattern version))
    (throw (ex-info "Expected a stable version in X.Y.Z format" {:version version})))
  (mapv bigint (str/split version #"\.")))

(defn latest-release
  "Fetches the latest stable upstream GitHub release and returns its metadata as a map."
  []
  (let [{tag :tag_name :keys [published_at draft prerelease]}
        (-> (http/get (str "https://api.github.com/repos/" upstream "/releases/latest")
                      {:headers {"Accept" "application/vnd.github+json"}})
            :body (json/parse-string true))
        version (when (and (string? tag) (str/starts-with? tag "v")) (subs tag 1))]
    (when (or draft prerelease)
      (throw (ex-info "Expected a published stable upstream release" {:tag tag})))
    (version-parts version)
    {:tag tag
     :version version
     :date (.toLocalDate (OffsetDateTime/parse published_at))
     :filename (str "sc-" tag "-linux-x86_64-gnu.tar.gz")}))

(defn download!
  "Downloads the contents of a URL to the given path and returns the written file's path."
  [url path]
  (fs/write-bytes path (:body (http/get url {:as :bytes}))))

(defn signed-checksum
  "Takes verified checksum manifest text and an archive filename, then returns its
  lowercase SHA-256 hex digest if there is exactly one match."
  [manifest filename]
  (let [digests (for [line (str/split-lines manifest)
                      :let [[_ digest name] (re-matches #"([a-fA-F0-9]{64}) [ *](.+)" line)]
                      :when (= name filename)]
                  (str/lower-case digest))]
    (when-not (= 1 (count digests))
      (throw (ex-info "Signed manifest must contain exactly one checksum for the selected archive"
                      {:filename filename :entries (count digests)})))
    (first digests)))

(defn verify-release!
  "Takes a download directory and release map, verifies the signed manifest and
  archive, and returns the verified archive digest."
  [dir {:keys [tag filename]}]
  (let [base (str "https://github.com/" upstream "/releases/download/" tag "/")
        sums (str "sc-" tag "-SHA256SUMS")
        manifest (fs/path dir sums)
        signature (fs/path dir (str sums ".minisig"))
        archive (fs/path dir filename)]
    (download! (str base sums) manifest)
    (download! (str base sums ".minisig") signature)
    (shell "minisign" "-V" "-P" minisign-key "-m" (str manifest) "-x" (str signature))
    (let [expected (signed-checksum (slurp (str manifest)) filename)]
      (download! (str base filename) archive)
      (let [actual (review/file-digest archive)]
        (when-not (= expected actual)
          (throw (ex-info "Archive does not match the signed SHA-256 digest"
                          {:filename filename :expected expected :actual actual}))))
      expected)))

(defn collect-inputs!
  "Takes a working directory and release map, verifies the archive, and returns its
  digest and the license input snapshot in a map."
  [dir {:keys [tag] :as release}]
  (let [checksum (verify-release! dir release)
        source (str "https://raw.githubusercontent.com/" upstream "/" tag "/")]
    (doseq [name ["LICENSE" "Cargo.lock"]]
      (download! (str source name) (fs/path dir name)))
    (let [{:keys [status body]} (http/get (str source "NOTICE") {:as :bytes :throw false})]
      (case status
        200 (fs/write-bytes (fs/path dir "NOTICE") body)
        404 nil
        (throw (ex-info "Could not check the tagged NOTICE file" {:tag tag :status status}))))
    {:checksum checksum :snapshot (review/snapshot dir release)}))

(defn render-spec
  "Fills the spec template with release metadata, the archive digest, the approved
  license expression, and whether NOTICE exists, then returns the spec text."
  [{:keys [tag version date]} checksum license-expression notice?]
  (let [date-format (DateTimeFormatter/ofPattern "EEE MMM dd yyyy" Locale/US)
        fields {"@VERSION@" version
                "@SHA256@" checksum
                "@LICENSE_EXPRESSION@" license-expression
                "@HAS_NOTICE@" (if notice? "1" "0")
                "@CHANGELOG@" (str "* " (.format date date-format) " Scalable CLI RPM maintainers - " version "-0\n"
                                   "- Package upstream release " tag)}
        template (slurp "scalable-cli.spec.in")]
    (doseq [field (keys fields)]
      (when-not (str/includes? template field)
        (throw (ex-info "Missing spec template field" {:field field}))))
    (str/replace template #"@[A-Z_0-9]+@"
                 #(or (get fields %) (throw (ex-info "Unknown spec template field" {:field %}))))))

(defn prepare!
  "Verifies a release, checks its license baseline, writes the RPM sources and spec
  to the destination directory, and returns that directory path."
  [dir {:keys [version filename] :as release}]
  (fs/with-temp-dir [tmp {:prefix "scalable-cli-release-"}]
    (let [{:keys [checksum snapshot]} (collect-inputs! tmp release)
          expression (review/approved-expression snapshot)
          notice? (contains? (:inputs snapshot) "source/NOTICE")
          spec (render-spec release checksum expression notice?)]
      (fs/create-dirs dir)
      (doseq [name (cond-> [filename "LICENSE"] notice? (conj "NOTICE"))]
        (fs/copy (fs/path tmp name) (fs/path dir name) {:replace-existing true}))
      (fs/copy dbus-license (fs/path dir dbus-license) {:replace-existing true})
      (when (and (not notice?) (fs/exists? (fs/path dir "NOTICE")))
        (fs/delete (fs/path dir "NOTICE")))
      (spit (str (fs/path dir "scalable-cli.spec")) spec)
      (println "Prepared Scalable CLI" version "with verified SHA-256" checksum)
      dir)))

(defn checkout-version
  "Reads the spec version from an OBS checkout directory, or returns nil if empty."
  [dir]
  (let [spec (fs/path dir "scalable-cli.spec")]
    (if (fs/exists? spec)
      (let [versions (re-seq #"(?m)^Version:[\t ]*([^\s]+)[\t ]*\r?$" (slurp (str spec)))]
        (when-not (= 1 (count versions))
          (throw (ex-info "Cannot determine the current OBS spec version" {})))
        (let [version (second (first versions))]
          (version-parts version)
          version))
      (do
        (when (seq (remove #(= ".osc" (fs/file-name %)) (fs/list-dir dir)))
          (throw (ex-info "Expected an empty OBS package or an existing scalable-cli.spec" {})))
        nil))))

(defn osc-command
  "Returns the osc command prefix as a vector, writing a credential config to the
  given temporary directory when credentials are supplied."
  [tmp]
  (let [username (not-empty (System/getenv "OBS_USERNAME"))
        password (not-empty (System/getenv "OBS_PASSWORD"))
        credentials [username password]]
    (cond
      (every? #(and % (not (re-find #"[\r\n]" %))) credentials)
      (let [config (fs/path tmp "oscrc")]
        (fs/create-file config {:posix-file-permissions "rw-------"})
        (spit (str config) (str "[general]\napiurl = " obs-api "\n\n[" obs-api "]\n"
                                "user = " username "\npass = " password "\n"
                                "credentials_mgr_class = osc.credentials.PlaintextConfigFileCredentialsManager\n"))
        ["osc" "--config" (str config) "-A" obs-api])

      (and (every? nil? credentials) (not= "true" (System/getenv "GITHUB_ACTIONS")))
      ["osc" "-A" obs-api]

      :else
      (throw (ex-info "Set both OBS_USERNAME and OBS_PASSWORD" {})))))

(defn check!
  "Prints the latest upstream release tag and archive filename, then returns nil."
  []
  (let [{:keys [tag filename]} (latest-release)]
    (println tag filename)))

(defn license-review!
  "Collects license evidence for the latest release, writes an unapproved baseline
  candidate, prints its location, and returns nil."
  []
  (let [release (latest-release)
        dir (fs/create-temp-dir {:prefix "scalable-cli-license-review-"})]
    (try
      (let [{:keys [snapshot]} (collect-inputs! dir release)
            candidate (fs/path dir review/baseline-path)]
        (spit (str candidate) (with-out-str (pprint/pprint snapshot)))
        (println "Verified license review inputs:" (str dir))
        (println "Unapproved candidate baseline:" (str candidate)))
      (catch Exception e
        (fs/delete-tree dir)
        (throw e)))))

(defn dry-run!
  "Prepares the latest release without contacting OBS, prints the output directory,
  and returns nil."
  []
  (let [release (latest-release)
        dir (fs/create-temp-dir {:prefix "scalable-cli-rpm-"})]
    (try
      (prepare! dir release)
      (println "Prepared sources in" (str dir) "(OBS was not contacted)")
      (catch Exception e
        (fs/delete-tree dir)
        (throw e)))))

(defn update-checkout!
  "Takes an OBS checkout directory, an osc command prefix, and a release map, then
  returns the commit process result or nil if skipped."
  [dir osc {:keys [version filename] :as release}]
  (let [current (checkout-version dir)]
    (if (and current (not (pos? (compare (version-parts version) (version-parts current)))))
      (println "Skipping: OBS already has" current "and latest upstream is" version)
      (let [opts {:dir (str dir)}]
        (prepare! dir release)
        (doseq [path (fs/glob dir "sc-v*-linux-x86_64-gnu.tar.gz")
                :when (not= filename (fs/file-name path))]
          (fs/delete path))
        (apply shell opts (concat osc ["addremove"]))
        (apply shell opts (concat osc ["commit" "-m" (str "Update Scalable CLI to " version)]))))))

(defn publish!
  "Checks out the Scalable CLI OBS package and submits the latest upstream release
  if newer, returning the commit process result or nil if skipped."
  []
  (let [release (latest-release)]
    (fs/with-temp-dir [tmp {:prefix "scalable-cli-obs-"}]
      (let [osc (osc-command tmp)
            dir (fs/path tmp package-name)]
        (apply shell (concat osc ["checkout" "-o" (str dir) project package-name]))
        (update-checkout! dir osc release)))))
