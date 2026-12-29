(ns wlmstr.core
  (:require
   [babashka.fs :as fs]
   [babashka.cli :as cli]
   [babashka.process :refer [shell]]
   [clojure.edn :as edn]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.java.io :as io]
   [camel-snake-kebab.core :as csk]))

(defn- underscore-path?
  "True when any path component below `dir` starts with `_`."
  [dir path]
  (some #(str/starts-with? (str %) "_")
        (fs/components (fs/relativize (fs/absolutize dir) (fs/absolutize path)))))

(defn find-papers
  ([dir] (find-papers dir {}))
  ([dir {:keys [all?]}]
   (let [exts #{"avif" "jpg" "jpeg" "jxl" "png" "gif" "pnm" "pbm" "pgm" "ppm"
                "pam" "tga" "tif" "tiff" "webp" "bmp" "ff" "svg"}]
     (->> (fs/glob dir "**" {:follow-links true})
          (filter fs/regular-file?)
          (filter #(some-> (fs/extension %) str/lower-case exts))
          (remove #(and (not all?) (underscore-path? dir %)))
          (map str)
          (sort)))))

(defn status-file-path []
  (fs/path (or (System/getenv "XDG_DATA_HOME")
               (fs/path (System/getProperty "user.home") ".local" "share"))
           "wlmstr" "data.json"))

(def status-keys [:dir-path :paper-path])

(defn load-status
  "Reads the status file. Both `snake_case` (written by the Rust version) and
  `camelCase` keys are accepted, and unknown keys such as the legacy `mode`
  are dropped so they are not written back. Returns an empty map when the
  file does not exist yet, so that `set` can create it."
  ([] (load-status (status-file-path)))
  ([path] (if (fs/exists? path)
            (-> (json/parse-string (slurp (fs/file path)) csk/->kebab-case-keyword)
                (select-keys status-keys))
            {})))

(defn load-status! []
  (let [status (load-status)]
    (when (nil? (:dir-path status))
      (throw (ex-info (str "status is not set; run `wlmstr set --dir DIR` first\n"
                           "status file: " (status-file-path))
                      {:babashka/exit 1})))
    status))

(defn write-status
  "Writes the status file atomically: the JSON is generated into a temporary
  file in the same directory and then moved over the target, so a failure
  while serializing cannot leave a truncated data.json behind."
  [data]
  (let [target (fs/file (status-file-path))
        dir (fs/parent target)]
    (fs/create-dirs dir)
    (let [tmp (fs/create-temp-file {:dir dir :prefix ".data" :suffix ".json"})]
      (try
        (with-open [w (io/writer (fs/file tmp))]
          (json/generate-stream (select-keys data status-keys) w
                                {:key-fn csk/->snake_case_string
                                 :pretty true}))
        (fs/move tmp target {:replace-existing true :atomic-move true})
        (catch Throwable t
          (fs/delete-if-exists tmp)
          (throw t))))))

(defn next-paper-path [list current direction]
  (case (str/lower-case (or direction "seq"))
    ("seq" "sequence") (or (second (drop-while #(not= % current) list)) (first list))
    ("pre" "previous") (or (second (drop-while #(not= % current) (reverse list))) (last list))
    ("rnd" "random") (rand-nth list)
    (throw (ex-info (str "unknown direction: " direction) {}))))

(defn change-paper [path]
  (shell "awww img --transition-type wave --transition-duration 0.5" path))

(def next-flags
  {"--print" :print, "-print" :print
   "--all"   :all,   "-all"   :all})

(defn parse-next-args
  "Splits the raw argument vector of `next` into flags and positional
  arguments. Parsing is done here instead of with babashka.cli because cli
  stops parsing options at the first positional argument and treats
  `-all` as the short flags `-a` and `-l`."
  [args]
  (reduce
   (fn [{:keys [flags positional] :as acc} arg]
     (if (str/starts-with? arg "-")
       (if-let [flag (next-flags arg)]
         (update acc :flags conj flag)
         (throw (ex-info (str "unknown option: " arg) {})))
       (update acc :positional conj arg)))
   {:flags #{} :positional []}
   args))

(defn next-paper [args]
  (let [{:keys [flags positional]} (parse-next-args args)
        status (load-status!)
        papers (find-papers (:dir-path status) {:all? (contains? flags :all)})
        current (:paper-path status)
        direction (first positional)
        next-path (next-paper-path papers current direction)]
    ;; --print only advances the saved state and prints the path, as in the
    ;; Rust version (used as: swaybg -i "$(wlmstr next --print)").
    (when-not (contains? flags :print)
      (change-paper next-path))
    (write-status (assoc status :paper-path next-path))
    next-path))

(defn status [_] (load-status!))

(defn set-status [{:keys [opts]}]
  (let [{:keys [dir new-path]} opts]
    (write-status
     (cond-> (load-status)
       dir      (assoc :dir-path (str dir))
       new-path (assoc :paper-path (str new-path))))
    "updated"))

(defn version [_]
  (let [config (some-> (System/getProperty "babashka.config")
                       slurp
                       edn/read-string)]
    (:wlmstr/version config)))

(defn help [_]
  "usage: next [seq|pre|rnd] [--print] [-all] | set --dir DIR --new-path FILE | status | version
  -all: include images under paths that start with `_`")

(defn -main [& args]
  (println
   (if (= "next" (first args))
     ;; `next` parses its own flags so that `-all`/`--print` work in any
     ;; position (see parse-next-args).
     (next-paper (rest args))
     (cli/dispatch
      [{:cmds ["status"]  :fn status}
       {:cmds ["set"]     :fn set-status}
       {:cmds ["version"] :fn version}
       {:cmds ["help"]    :fn help}]
      args))))
