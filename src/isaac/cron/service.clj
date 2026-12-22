;; mutation-tested: 2026-05-06
(ns isaac.cron.service
  (:require
    [clojure.string :as str]
    [isaac.agent.attention :as attention]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.delivery.queue :as delivery-queue]
    [isaac.agent.comm.protocol :as comm]
    [isaac.agent.frequencies :as frequencies]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.turn.queue :as turn-queue]
    [isaac.cron.state :as state]
    [isaac.cron.rules :as rules]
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
  [ctx cfg job-name freq session-store*]
  (let [root   (:root ctx)
        target (frequencies/resolve-session-targets freq session-store*)]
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

(defn- deferred-turn? [result]
  ;; The bridge holds a turn behind a busy session and returns at once with
  ;; {:dispatched? false :reason :waiting-session :held-id ...}; the turn runs
  ;; later from the queue. That is a deferral, not an empty reply.
  (and (false? (:dispatched? result)) (= :waiting-session (:reason result))))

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

(defn- run-label [scheduled-at]
  (cron/format-zoned-date-time scheduled-at))

(defn- record-outcome!
  "Settles one cron run from its turn result: delivery, log and state. held-id
   is the queued turn being settled, or nil for a turn that ran directly. A
   turn that replied without a tool server it may use is degraded."
  [root cfg job-name {:keys [comm to]} run-at held-id result]
  (maybe-enqueue-delivery! {:comm comm :to to} result)
  (let [succeeded? (successful-turn? result)
        servers    (when succeeded? (seq (sort (map name (:unavailable-tool-servers result)))))
        error      (cond
                     (not succeeded?) (failure-summary result)
                     servers          (str "tool server unavailable: " (str/join ", " servers)))]
    (cond
      (not succeeded?)
      (log/warn :cron/job-failed
                :job (str job-name)
                :outcome (failure-outcome result)
                :message error
                :held-id held-id)

      servers
      (do (log/warn :cron/job-degraded :job (str job-name) :servers (vec servers) :held-id held-id)
          (attention/maybe-notify! (assoc cfg :root root) [:cron/job-degraded (str job-name)]
                                   (str "Cron job " job-name " degraded: " error)))

      :else
      (log/info :cron/job-succeeded :job (str job-name) :held-id held-id))
    (state/update-job-state! root job-name
                             #(-> (merge % {:last-run    run-at
                                            :last-status (cond (not succeeded?) :failed
                                                               servers          :degraded
                                                               :else            :succeeded)
                                            :last-error  error})
                                  (dissoc :held-id)))))

;; region ----- Deferred completion -----

;; A turn held behind a busy session keeps the charge's comm as the queue's
;; live comm, and the woken turn ends on it (isaac.agent.turn.queue/live-comm).
;; Cron's comm is that completion hook: on-turn-end settles the deferred job.
(deftype CronComm [on-end])

(extend CronComm
  comm/Comm
  (merge comm/defaults
         {:on-turn-end (fn [^CronComm this _session-key result] ((.-on-end this) result))
          :send!       (fn [_ _] {:ok false :transient? false})}))

(defn- settle-deferred! [root cfg job-name job run-at held-id result]
  (when (= held-id (:held-id (get (state/read-state root) (str job-name))))
    (record-outcome! root cfg job-name job run-at held-id result)))

(defn- parked?
  "A turn ending that is only a weather park: isaac-agent re-drives it later
   and finishes its record then, so the deferred job keeps waiting on it."
  [result]
  (= "suspended" (:stopReason result)))

(defn- completion-hook
  "Returns [comm arm!]. The comm remembers a turn end that comes before
   arm! is called; arm! settles it once the deferral has been recorded."
  [root cfg job-name job run-at]
  (let [slot   (atom {:phase :dispatching})
        on-end (fn [result]
                 (when-not (parked? result)
                   (let [[old] (swap-vals! slot #(if (= :armed (:phase %))
                                                   (assoc % :phase :settled)
                                                   (assoc % :phase :ended :result result)))]
                     (when (= :armed (:phase old))
                       (settle-deferred! root cfg job-name job run-at (:held-id old) result)))))
        arm!   (fn [held-id]
                 (let [[old] (swap-vals! slot #(if (= :ended (:phase %))
                                                 (assoc % :phase :settled)
                                                 {:phase :armed :held-id held-id}))]
                   (when (= :ended (:phase old))
                     (settle-deferred! root cfg job-name job run-at held-id (:result old)))))]
    [(->CronComm on-end) arm!]))

(def ^:private waiting-states #{:queued :held :waiting-session :running})

(def ^:private max-hops 4)

(defn- resolve-held-record
  "The record that carries a held turn's ending. A boot resume closes the
   interrupted record with :resumed-by; a coalesced member points
   :merged-into the record that ran. Follows at most max-hops pointers."
  [held-id]
  (loop [record (turn-queue/read-held held-id)
         hops   0]
    (let [next-id (or (:resumed-by record) (:merged-into record))]
      (if (and next-id (< hops max-hops))
        (recur (turn-queue/read-held next-id) (inc hops))
        record))))

(defn- stored-result
  "A turn result rebuilt from a finished record: its stored reply (isaac-agent
   keeps it once the live comm is gone, e.g. after a restart) or its error."
  [{:keys [state outcome reply reason]}]
  (when (= :finished state)
    (cond
      (and (= :ok outcome) reply) {:content reply}
      (= :error outcome)          {:error :error :message reason})))

(defn- pending-held-id
  "The job's previous deferred turn id while waiting, running or parked.
   Only a finished turn is reconciled and delivered; never discard a live
   weather continuation because a cron clock crossed a timeout."
  [root cfg job-name job]
  (let [job-state (get (state/read-state root) (str job-name))]
    (when-let [held-id (:held-id job-state)]
      (let [record (binding [turn-queue/*root* root] (resolve-held-record held-id))
            stored (stored-result record)]
        (if (or (contains? waiting-states (:state record))
                (= :suspended (:state record)))
          held-id
          (do (log/info :cron/held-settled
                        :job (str job-name)
                        :held-id held-id
                        :state (:state record)
                        :outcome (:outcome record)
                        :delivered? (contains? stored :content))
              (when (and stored
                         (settle-deferred! root cfg job-name job (:last-run job-state) held-id stored)
                         (contains? stored :content))
                (binding [turn-queue/*root* root]
                  (turn-queue/clear-reply! (:id record) :delivered)))
              nil))))))

;; endregion ^^^^^ Deferred completion ^^^^^

(defn- dispatch-job! [ctx cfg job-name {:keys [crew prompt] :as job} scheduled-at session-store* freq session-key]
  (let [root          (:root ctx)
        run-at        (run-label scheduled-at)
        session       (store/get-session session-store* session-key)
        [comm* arm!]  (completion-hook root cfg job-name job run-at)
        _             (log/info :cron/job-fired :job (str job-name) :session session-key :scheduled-at run-at)
        result        (binding [memory/*now* (.toInstant scheduled-at)]
                        (bridge/dispatch!
                          (charge/build {:session-key    session-key
                                         :input          prompt
                                         :config         (assoc cfg :root root)
                                         :crew           (or (:with-crew freq) (:crew session) crew)
                                         :model-override (:with-model freq)
                                         :guidance       cron-guidance
                                         :origin         {:kind :cron :name (str job-name)}
                                         :comm           comm*})))]
    (if (deferred-turn? result)
      (do
        (log/info :cron/job-deferred
                  :job (str job-name)
                  :reason (:reason result)
                  :held-id (:held-id result))
        (state/write-job-state! root job-name {:last-run    run-at
                                               :last-status :deferred
                                               :last-error  nil
                                               :held-id     (:held-id result)})
        (arm! (:held-id result)))
      (record-outcome! root cfg job-name job run-at nil result))
    result))

(defn- fire-job! [ctx cfg job-name job scheduled-at]
  (let [root (:root ctx)]
    (if-let [held-id (pending-held-id root cfg job-name job)]
      (do
        (log/info :cron/job-skipped :job (str job-name) :held-id held-id :scheduled-at (run-label scheduled-at))
        {:skipped? true :held-id held-id})
      (let [session-store* (or (:session-store ctx) (nexus/get-in [:sessions :store]))
            freq           (job->frequencies job)
            resolved       (resolve-session-key! ctx cfg job-name freq session-store*)]
        (if (:error resolved)
          (do
            (log/warn :cron/no-session :job (str job-name) :message (:message resolved))
            (state/write-job-state! root job-name {:last-run    (run-label scheduled-at)
                                                   :last-status :failed
                                                   :last-error  (:message resolved)})
            resolved)
          (dispatch-job! ctx cfg job-name job scheduled-at session-store* freq (:session-key resolved)))))))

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
