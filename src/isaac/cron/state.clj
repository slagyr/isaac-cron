(ns isaac.cron.state
  (:require
    [clojure.edn :as edn]
    [clojure.pprint :as pprint]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]))

(defn- cron-state-path [root]
  (str root "/cron.edn"))

(defn- write-edn [value]
  (binding [*print-namespace-maps* false]
    (with-out-str (pprint/pprint value))))

(defn- runtime-root []
  (or (loader/root) (throw (ex-info "cron state requires :root" {}))))

(defn- runtime-fs! []
  (or (fs/instance) (throw (ex-info "cron state requires :fs in system" {}))))

;; Scheduler handlers and live turn completions share one state file, even
;; when they update different jobs. Serialize the whole read/modify/write.
(defonce ^:private state-lock (Object.))

(defn read-state
  ([] (read-state (runtime-root)))
  ([root]
   (locking state-lock
     (let [fs*  (runtime-fs!)
           path (cron-state-path root)]
       (if (fs/exists? fs* path)
         (or (edn/read-string (fs/slurp fs* path)) {})
         {})))))

(defn update-job-state!
  "Replaces one job's state with (f current); current is nil when absent."
  [root job-name f]
  (locking state-lock
    (let [fs*     (runtime-fs!)
          path    (cron-state-path root)
          updated (update (read-state root) (str job-name) f)]
      (fs/mkdirs fs* (fs/parent path))
      (fs/spit fs* path (write-edn updated))
      updated)))

(defn write-job-state!
  ([job-name attrs]
   (write-job-state! (runtime-root) job-name attrs))
  ([root job-name attrs]
   (update-job-state! root job-name #(merge % attrs))))

(defn archive-job! [root job-name job outcome]
  (locking state-lock
    (let [fs*     (runtime-fs!)
          path    (cron-state-path root)
          updated (-> (read-state root)
                      (assoc-in [:history (str job-name)] (merge job outcome))
                      (dissoc (str job-name)))]
      (fs/spit fs* path (write-edn updated))
      updated)))
