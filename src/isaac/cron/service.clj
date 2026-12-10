;; mutation-tested: 2026-05-06
(ns isaac.cron.service
  (:require
    [clojure.string :as str]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.config.defaults :as defaults]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.delivery.queue :as delivery-queue]
    [isaac.agent.comm.null :as null-comm]
    [isaac.agent.tool.names :as names]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.agent.frequencies :as frequencies]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.memory :as memory]
    [isaac.cron.rules :as rules]
    [isaac.cron.state :as state]
    [isaac.foundation.config.mutate :as mutate]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.reconfigurable :as reconfigurable]
    [isaac.foundation.scheduler.cron :as cron]
    [isaac.foundation.scheduler.runtime :as scheduler])
  (:import
    (java.time Duration ZoneId ZonedDateTime)))

(def ^:private default-tick-ms 30000)

(def ^:private cron-guidance
  "Scheduled cron turn; the user may not see your reply.")

(defn- task-id [job-name]
  (keyword "cron" (str job-name)))

(declare start! stop!)

(deftype CronModule [root config* runner*]
  reconfigurable/Reconfigurable
  (on-load [_ slice]
    (reset! config* (or slice {}))
    (when (seq slice)
      (reset! runner* (start! {:cfg (or (loader/snapshot "cron reconcile lifecycle — ambient config at boundary") {}) :root root}))))
  (on-config-change! [_ _old-slice new-slice]
    (when (not= @config* (or new-slice {}))
      (when-let [runner @runner*]
        (stop! runner))
      (reset! runner* nil)
      (reset! config* (or new-slice {}))
      (when (seq new-slice)
        (reset! runner* (start! {:cfg (or (loader/snapshot "cron reconcile lifecycle — ambient config at boundary") {}) :root root})))))
  (on-unload [_ _slice]
    (when-let [runner @runner*]
      (stop! runner))
    (reset! runner* nil)
    (reset! config* {}))
  Object
  (toString [_] "CronModule"))

(defn make [host]
  (->CronModule (:root host) (atom {}) (atom nil)))

(defn- ->job-name [job-name]
  (if (keyword? job-name) (name job-name) (str job-name)))

(defn- cron-jobs [cfg]
  (->> (reduce-kv (fn [jobs job-name job]
                    (assoc jobs (->job-name job-name) job))
                  (sorted-map)
                  (or (:cron cfg) {}))
       seq))

(defn job-state [instance job-name]
  (let [jobs @(.config* ^CronModule instance)]
    (or (get jobs job-name)
        (get jobs (keyword job-name)))))

(defn- zone-id [cfg]
  (if-let [tz (:tz cfg)]
    (ZoneId/of tz)
    (ZoneId/systemDefault)))

(defn- normalized-now [now zone]
  (cond
    (instance? ZonedDateTime now) (.withZoneSameInstant ^ZonedDateTime now zone)
    now (ZonedDateTime/ofInstant now zone)
    :else (ZonedDateTime/ofInstant (memory/now) zone)))

(defn- turn-content [result]
  ;; isaac-g71i seam: a normalized provider response carries its text at
  ;; [:response :content]. Without this arm a targeted cron job resolves an
  ;; empty body and silently enqueues no delivery.
  (or (get-in result [:response :content])
      (get-in result [:response :message :content])
      (get-in result [:message :content])
      (:content result)
      ""))

(defn- maybe-enqueue-delivery! [{:keys [comm to]} result]
  (when (and comm to (not (:error result)))
    (when-let [content (not-empty (str/trim (turn-content result)))]
      (delivery-queue/enqueue! {:comm    comm
                                :target  to
                                :to      to
                                :content content}))))

(def ^:private frequency-keys
  [:session :session-tags :crew :prefer :create
   :with-crew :with-model :with-effort :with-context-mode])

(defn- job->frequencies [job]
  ;; cron default is :always (fresh session per fire) — preserves the historical
  ;; behavior; a job opts into resume/select via :create + :crew/:session/etc.
  (merge {:create :always}
         (select-keys job frequency-keys)))

(defn- resolve-session-key!
  "Resolve the cron job's frequencies to a concrete session key, creating one
   (with crew/tags + :with-* overrides projected) when the policy calls for it.
   Returns {:session-key id} or {:error ... :message ...}."
  [ctx cfg job-name freq session-store* target]
  (let [root (:root ctx)]
    (cond
      (:error target) target

      (:create? target)
      (let [create-opts (merge {:config        (assoc cfg :root root)
                                :root          root
                                :origin        {:kind :cron :name (str job-name)}
                                :session-store session-store*}
                               (:create-identity target)
                               (frequencies/behavioral-override freq))]
        {:session-key (:id (session-ctx/create-with-resolved-behavior!
                             (:session-key target) create-opts))})

      :else {:session-key (:session-key target)})))

(defn- assistant-content [result]
  (not-empty (str/trim (turn-content result))))

(defn- successful-turn? [result]
  (and (not (:error result))
       (not (:unavailable? result))
       (boolean (assistant-content result))))

(defn- failure-outcome [result]
  (cond
    (:unavailable? result) :unavailable
    (:error result) :error
    :else :empty-reply))

(defn- failure-summary [result]
  (or (when (:unavailable? result)
        (str "provider unavailable"
             (when-let [reason (:reason result)]
               (if (= :silence reason)
                 " (silence; empty assistant reply)"
                 (str " (" (name reason) ")")))))
      (:message result)
      (when-let [error (:error result)]
        (if (keyword? error) (name error) (str error)))
      "empty assistant reply"))

(defn- missing-required-tools
  "Check registered, permitted tools, never policy-only names with no provider behind them."
  [cfg crew-id required]
  (when (seq required)
    (let [global (defaults/tools cfg)
          local  (get-in cfg [:crew crew-id :tools])
          index  (:module-index cfg)]
      ;; Activate lazy tool modules and ask dynamic providers before comparing.
      (tool-registry/ensure-policy-tools! index
                                          (concat (names/policy-list (:allow global))
                                                  (names/policy-list (:allow local))
                                                  required))
      (let [offered (->> (tool-registry/all-tools)
                         (map :name)
                         (filter #(names/cascade-allowed? global local %)))]
        (seq (remove (fn [token] (some #(names/matches? token %) offered)) required))))))

(defn- missing-tools-error [missing]
  (str "required tools unavailable: " (str/join ", " (map #(subs (str %) 1) missing))))

(defn- fire-job! [ctx cfg job-name {:keys [crew prompt comm to] :as job} scheduled-at]
  (let [root           (:root ctx)
        session-store* (or (:session-store ctx) (nexus/get-in [:sessions :store]))
        freq           (job->frequencies job)
        target         (frequencies/resolve-session-targets freq session-store*)
        crew-id        (or (:with-crew freq)
                           (some-> (store/get-session session-store* (:session-key target)) :crew)
                           (:crew freq) crew (defaults/crew-id cfg))
        missing        (when-not (:error target)
                         (missing-required-tools cfg crew-id (:requires job)))
        error          (when missing (missing-tools-error missing))
        resolved       (when-not (or (:error target) missing)
                         (resolve-session-key! ctx cfg job-name freq session-store* target))]
    (cond
      missing
      (do
        (log/warn :cron/job-failed :job (str job-name) :outcome :missing-tools :message error)
        (state/write-job-state! root job-name {:last-run    (cron/format-zoned-date-time scheduled-at)
                                               :last-status :failed
                                               :last-error  error})
        {:error :missing-tools :message error})

      (:error (or resolved target))
      (do
        (log/warn :cron/no-session :job (str job-name) :message (:message (or resolved target)))
        (state/write-job-state! root job-name {:last-run    (cron/format-zoned-date-time scheduled-at)
                                               :last-status :failed
                                               :last-error  (:message (or resolved target))})
        (or resolved target))
      :else
      (let [session-key (:session-key resolved)
            session     (store/get-session session-store* session-key)
            result      (binding [memory/*now* (.toInstant scheduled-at)]
                          (bridge/dispatch!
                            (charge/build {:session-key    session-key
                                           :input          prompt
                                           :config         (assoc cfg :root root)
                                           :crew           (or (:with-crew freq) (:crew session) crew)
                                           :model-override (:with-model freq)
                                           :guidance       cron-guidance
                                           :origin         {:kind :cron :name (str job-name)}
                                           :comm           null-comm/channel})))
            _           (maybe-enqueue-delivery! {:comm comm :to to} result)
            succeeded?  (successful-turn? result)
            outcome     (when-not succeeded? (failure-outcome result))
            error       (when-not succeeded? (failure-summary result))]
        (when-not succeeded?
          (log/warn :cron/job-failed
                    :job (str job-name)
                    :outcome outcome
                    :message error))
        (state/write-job-state! root job-name {:last-run    (cron/format-zoned-date-time scheduled-at)
                                               :last-status (if succeeded? :succeeded :failed)
                                               :last-error  error})
        result))))

(defn- remove-finite! [ctx job-name job now status]
  (let [root (:root ctx)
        result (mutate/unset-config root (str "cron." job-name))]
    (if (= :ok (:status result))
      (state/archive-job! root job-name job (assoc (get (state/read-state root) job-name)
                                                 :last-status status
                                                 :removed-at (cron/format-zoned-date-time now)))
      (log/error :cron/remove-failed :job job-name :result result))))

(defn- handle-scheduled-job! [ctx cfg tick-ms job-name job {:keys [scheduled-at now]}]
  (let [zone          (zone-id cfg)
        scheduled-zdt (ZonedDateTime/ofInstant scheduled-at zone)
        now-zdt       (normalized-now now zone)]
    (if (and (:at job)
             (> (cron/late-by-ms scheduled-zdt now-zdt)
                (.toMillis ^Duration (rules/window (:late-window job)))))
      (do (log/warn :cron/one-shot-expired :job job-name)
          (remove-finite! ctx job-name job now-zdt :expired))
      (if (or (:at job) (< (cron/late-by-ms scheduled-zdt now-zdt) tick-ms))
        (do
          (try
            (fire-job! ctx cfg job-name job scheduled-zdt)
            (catch Exception e
              (log/ex :cron/job-failed e :job job-name)
              (state/write-job-state! (:root ctx) job-name
                                      {:last-run (cron/format-zoned-date-time scheduled-zdt)
                                       :last-status :failed :last-error (.getMessage e)})))
          (when (and (rules/finite? job)
                     (or (:at job) (nil? (rules/next-fire job (str zone) scheduled-at))))
            (remove-finite! ctx job-name job now-zdt
                            (:last-status (get (state/read-state (:root ctx)) job-name)))))
        (log/warn :cron/missed-schedule
                  :job job-name :scheduled-at (cron/format-zoned-date-time scheduled-zdt))))))

(defn start! [{:keys [cfg root session-store tick-ms]
                 :or   {tick-ms default-tick-ms}}]
  (let [root        (or root (loader/root))
        session-store    (or session-store (nexus/get-in [:sessions :store]))
        shared-scheduler (or (nexus/get :scheduler)
                             (throw (ex-info "cron scheduler requires :scheduler in isaac.foundation.nexus" {})))
        runtime-ctx      {:root root :session-store session-store}
        zone             (str (zone-id cfg))
        task-ids         (reduce (fn [ids [job-name job]]
                                   (try
                                     (rules/validate-job! job zone)
                                     (scheduler/schedule! shared-scheduler
                                                          {:id      (task-id job-name)
                                                           :trigger (rules/trigger job zone)
                                                           :handler (fn [scheduler-ctx]
                                                                      (handle-scheduled-job! runtime-ctx cfg tick-ms job-name job scheduler-ctx))})
                                     (conj ids (task-id job-name))
                                     (catch Exception e
                                       (log/error :config/validation-error :key (str "cron." job-name)
                                                  :message (.getMessage e))
                                       ids)))
                                  []
                                  (cron-jobs cfg))]
    {:scheduler shared-scheduler
     :task-ids  task-ids}))

(defn stop! [{:keys [scheduler task-ids]}]
  (doseq [id task-ids]
    (scheduler/cancel! scheduler id)))
