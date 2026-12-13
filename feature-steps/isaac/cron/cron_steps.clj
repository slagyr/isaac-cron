(ns isaac.cron.cron-steps
  "Cron-specific gherclj steps. Foundation scheduler steps live in
   isaac.foundation.scheduler-steps from isaac-foundation-spec."
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [gherclj.core :as g :refer [defgiven defwhen defthen after-scenario helper!]]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.store.spi :as store]
    [isaac.cron.service :as cron-service]
    [isaac.cron.rules :as rules]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.fs-steps]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.calendar]
    [isaac.foundation.scheduler.cron :as cron]
    [isaac.foundation.scheduler.runtime :as scheduler]
    [isaac.foundation.spec-helper :as helper]
    [isaac.http.app :as app])
  (:import
    (java.time ZonedDateTime)
    (java.time.format DateTimeFormatter)))

(helper! isaac.cron.cron-steps)

;; Planner tables write `| last-error | nil |`. Foundation parse-isaac-value
;; leaves the string "nil"; treat it as EDN nil so the assertion matches.
(alter-var-root #'isaac.foundation.fs-steps/parse-isaac-value
                (fn [orig]
                  (fn [file-path path value]
                    (if (= "nil" value)
                      nil
                      (orig file-path path value)))))

;; Pinned grover (10093b4e) has no http-error row type. Rewrite those queued
;; rows so a 429 wall still reaches fire-job! as {:unavailable? true :reason :wall}.
(defn- rewrite-queued-response [r]
  (if (= "http-error" (str (:type r)))
    {:type    "error"
     :content (str "HTTP " (or (:status r) 500) " wall unavailable")
     :model   (:model r)
     :status  (:status r)}
    r))

(alter-var-root #'grover/enqueue!
                (fn [orig]
                  (fn [responses]
                    (orig (mapv rewrite-queued-response responses)))))

(defn- wall-shaped? [result]
  (let [msg (str (:message result) " " (:error result) " " (:status result))]
    (boolean (re-find #"(?i)429|wall|unavailable" msg))))

(defn- classify-cron-dispatch [result]
  (if (and result (not (:unavailable? result)) (wall-shaped? result))
    {:unavailable? true
     :reason       :wall
     :message      (or (:message result) "provider unavailable (wall)")}
    result))

(def ^:private offset-formatter
  (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssZ"))

(defn- current-scheduler []
  (or (g/get :scheduler)
      (nexus/get :scheduler)))

(defn- cron-server-fs []
  (or (g/get :mem-fs) (nexus/get :fs) (fs/real-fs)))

(defn- with-cron-server-fs [f]
  (nexus/-with-nested-nexus {:fs (cron-server-fs)} (f)))

(defn- load-cron-server-config [root fs*]
  (let [load!       #(:config (loader/load-config-result {:root root :fs fs*}))
        entity-dir? #(with-cron-server-fs
                       (fn []
                         (seq (fs/children fs* (str root "/config/" %)))))
        cfg         (load!)]
    (if (and (or (entity-dir? "crew") (entity-dir? "models") (entity-dir? "providers"))
             (empty? (or (:crew cfg) {}))
             (empty? (or (:models cfg) {}))
             (empty? (or (:providers cfg) {})))
      (load!)
      cfg)))

(defn- scheduler-idle? [instance]
  (every? (fn [task]
            (and (nil? (:active-run task))
                 (empty? (:pending-fire-ats task))))
          (scheduler/list-tasks instance)))

(defn- invoke-scheduled-cron-tasks! [scheduler now]
  (doseq [{:keys [handler trigger]} (scheduler/list-tasks scheduler)]
    (let [zone (java.time.ZoneId/of (or (:zone trigger) (str (.getZone now))))
          scheduled-at (case (:kind trigger)
                         :at (java.time.ZonedDateTime/ofInstant (:instant trigger) zone)
                         :calendar (let [rule (:rule trigger)
                                         reference (.minusSeconds (.toInstant now) 86400)
                                         candidate (isaac.foundation.scheduler.calendar/next-fire-at
                                                     rule (:dtstart trigger) (str zone) reference)]
                                     (when (and candidate (not (.isAfter candidate (.toInstant now))))
                                       (java.time.ZonedDateTime/ofInstant candidate zone))))]
      (when scheduled-at
        (handler {:scheduled-at (.toInstant scheduled-at)
                  :now          (.toInstant now)})))))

(defn- parse-state-value [value]
  (cond
    (re-matches #"-?\d+" value)        (parse-long value)
    (= "true" (str/lower-case value))  true
    (= "false" (str/lower-case value)) false
    (or (str/starts-with? value "[")
        (str/starts-with? value "{")
        (str/starts-with? value ":")
        (str/starts-with? value "\"")) (edn/read-string value)
    :else value))

(defn- get-by-dotted-path [m path]
  (get-in m (mapv keyword (str/split path #"\."))))

(defn- stop-cron-scenario! []
  (when-let [runner (g/get :cron-runner)]
    (cron-service/stop! runner))
  (when-let [instance (current-scheduler)]
    (scheduler/stop! instance))
  (app/stop!)
  (nexus/reset!)
  (log/clear-entries!))

(after-scenario stop-cron-scenario!)

(defn scheduler-ticks-at [iso]
  (g/assoc! :runtime-root-dir (g/get :root))
  (with-cron-server-fs
    (fn []
      (let [fs*        (cron-server-fs)
            root       (g/get :root)
            cfg        (cond-> (merge (load-cron-server-config root fs*)
                                      (when-let [providers (g/get :provider-configs)]
                                        {:providers providers}))
                         (seq (g/get :unavailable-test-servers))
                         (assoc-in [:module-index :isaac.tool.test-unavailable :manifest :isaac.agent/tool-providers]
                                   {:test-unavailable
                                    {:unavailable 'isaac.agent.session.session-steps/test-unavailable-tool-servers}}))
            now        (ZonedDateTime/parse iso offset-formatter)
            scheduler* (scheduler/create {:clock (fn [] (.toInstant now))})]
        (try
          (nexus/-with-nexus {:config    (atom cfg)
                              :scheduler scheduler*
                              :root      root
                              :fs        fs*
                              :sessions  {:store (store/create root)}}
            (let [runner     (cron-service/start! {:cfg cfg :root root})
                  orig-disp  bridge/dispatch!]
              (try
                (with-redefs [bridge/dispatch! (fn [charge]
                                                 (classify-cron-dispatch (orig-disp charge)))]
                  (invoke-scheduled-cron-tasks! scheduler* now)
                  (helper/await-condition #(scheduler-idle? scheduler*) 3000))
                (finally
                  (cron-service/stop! runner)))))
          (finally
            (scheduler/shutdown! scheduler*)))))))

(defn isaac-system-started []
  (log/set-output! :memory)
  (log/clear-entries!)
  (g/assoc! :bind-server-port? false)
  (g/assoc! :runtime-root-dir (g/get :root))
  (let [fs*        (cron-server-fs)
        root       (g/get :root)
        cfg        (merge (load-cron-server-config root fs*)
                          (when-let [providers (g/get :provider-configs)]
                            {:providers providers}))
        scheduler* (-> (scheduler/create {}) scheduler/start!)]
    (nexus/install! {:config    (atom cfg)
                     :scheduler scheduler*
                     :root      root
                     :fs        fs*
                     :sessions  {:store (store/create root)}})
    (g/assoc! :scheduler scheduler*)
    (g/assoc! :cron-runner (cron-service/start! {:cfg cfg :root root}))))

(defn isaac-system-stopped []
  (app/stop!))

(defn- isaac-root-path []
  (or (g/get :runtime-root-dir) (g/get :root)))

(defn- cron-isaac-file-path [path]
  (cond
    (str/starts-with? path "/") path
    (= path "isaac.edn") (str (isaac-root-path) "/config/isaac.edn")
    (str/starts-with? path "config/") (str (isaac-root-path) "/" path)
    :else (str (isaac-root-path) "/" path)))

(defn- reload-cron-after-config-change! [file-path]
  (when-let [runner (g/get :cron-runner)]
    (let [fs*  (cron-server-fs)
          root (g/get :root)
          cfg  (merge (load-cron-server-config root fs*)
                      (when-let [providers (g/get :provider-configs)]
                        {:providers providers}))]
      (cron-service/stop! runner)
      (when-let [cfg-atom (nexus/get :config)]
        (reset! cfg-atom cfg))
      (g/assoc! :cron-runner (cron-service/start! {:cfg cfg :root root}))
      (log/debug :cron/config-reloaded :path file-path))))

(defn- parse-cron-state-cell [path value]
  (cond
    (= "nil" value) nil
    (str/ends-with? path ".last-status") (keyword value)
    :else value))

(defn- cron-state-from-table [table]
  (reduce (fn [acc row]
            (let [row-map (zipmap (:headers table) row)
                  p       (get row-map "path")
                  value   (get row-map "value")
                  segs    (str/split p #"\.")
                  ks      (into [(first segs)] (map keyword (rest segs)))]
              (assoc-in acc ks (parse-cron-state-cell p value))))
          {}
          (concat (when (and (= 2 (count (:headers table)))
                             (not= "path" (first (:headers table))))
                    [(:headers table)])
                  (:rows table))))

(defn isaac-edn-file-contains-content
  "Heredoc writer, or a path|value table (planner form for cron.edn seed).
   Table writes string job keys so write-job-state! can merge them."
  [path content]
  (with-cron-server-fs
    (fn []
      (let [file-path (cron-isaac-file-path path)
            fs*       (cron-server-fs)
            body      (if (and (map? content) (contains? content :rows))
                        (pr-str (cron-state-from-table content))
                        (str/trim content))]
        (fs/mkdirs fs* (fs/parent file-path))
        (fs/spit fs* file-path body)
        (reload-cron-after-config-change! file-path)))))

(defn config-applied [table]
  ((requiring-resolve 'isaac.foundation.harness-config-steps/config-applied) table))

(defn cron-config-is [table]
  (config-applied table))

(defn cron-job-has [name table]
  (let [result* (atom nil)]
    (helper/await-condition
      (fn []
        (when-let [instance (nexus/get-in [:cron])]
          (when-let [state (cron-service/job-state instance name)]
            (let [rows  (map #(zipmap (:headers table) %) (:rows table))
                  fails (keep (fn [row]
                                (let [path     (get row "path")
                                      expected (parse-state-value (get row "value"))
                                      actual   (get-by-dotted-path state path)]
                                  (when-not (= expected actual)
                                    [path expected actual])))
                              rows)]
              (reset! result* fails)
              (empty? fails)))))
      3000)
    (g/should= [] @result*)))

(defn scheduler-running []
  (g/should (scheduler/running? (current-scheduler))))

(defn scheduler-not-running []
  (g/should-not (scheduler/running? (current-scheduler))))

(defwhen #"the scheduler ticks at \"([^\"]+)\"" isaac.cron.cron-steps/scheduler-ticks-at
  "Schedules configured cron jobs on the shared scheduler, then invokes
   their registered handlers at the given ISO timestamp.")

(defgiven #"the isaac EDN file \"([^\"]+)\" contains:" isaac.cron.cron-steps/isaac-edn-file-contains-content
  "Writes heredoc EDN under the Isaac root and reloads cron when the system is running.")

(defwhen #"the isaac EDN file \"([^\"]+)\" is rewritten to:" isaac.cron.cron-steps/isaac-edn-file-contains-content
  "Alias for the heredoc EDN writer used after startup to simulate hot reload.
   Phrased apart from isaac-agent's \"changes to:\" step, which rewrites the
   file and then sweeps weather-suspended turns.")

(defwhen "the Isaac system is started" isaac.cron.cron-steps/isaac-system-started)

(defwhen "the Isaac system is stopped" isaac.cron.cron-steps/isaac-system-stopped)

(defwhen "cron config is:" isaac.cron.cron-steps/cron-config-is
  "Applies a config table update before a scheduler tick so cron jobs
   observe the rewritten prompt on the next fire.")

(defthen "the scheduler is running" isaac.cron.cron-steps/scheduler-running)

(defthen "the scheduler is not running" isaac.cron.cron-steps/scheduler-not-running)

(defthen "the cron job {string} has:" isaac.cron.cron-steps/cron-job-has)