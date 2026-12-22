(ns isaac.cron.service-spec
  (:require
    [isaac.agent.attention :as attention]
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.delivery.queue :as delivery-queue]
    [isaac.agent.comm.null :as null-comm]
    [isaac.agent.comm.protocol :as comm]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.tool.memory :as memory]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.turn.queue :as turn-queue]
    [isaac.agent.turn.worker :as worker]
    [isaac.cron.service :as sut]
    [isaac.cron.state :as state]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.runtime :as runtime]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.foundation.scheduler.runtime :as scheduler-core]
    [isaac.foundation.spec-helper :as helper]
    [speclj.core :refer :all]))

(describe "cron scheduler"

  (helper/with-captured-logs)

  #_{:clj-kondo/ignore [:invalid-arity]}
  (around [it]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (it)))

  (describe "CronModule lifecycle"

    (it "starts the scheduler on startup when cron jobs are present"
      (let [started (atom nil)
          module  (sut/make {:root "/test/isaac"})]
        (with-redefs [sut/start! (fn [opts]
                                   (reset! started opts)
                                   ::runner)]
          (runtime/on-load module {"health-check" {:when "FREQ=DAILY;BYHOUR=9"}})
          (should= {:cfg (or (loader/snapshot "spec") {}) :root "/test/isaac"}
                   @started))))

    (it "stops the old scheduler and restarts it when the slice changes"
      (let [started (atom [])
            stopped (atom [])
            module  (sut/make {:root "/test/isaac"})]
        (with-redefs [sut/start! (fn [opts]
                                   (swap! started conj opts)
                                   (keyword (str "runner-" (count @started))))
                      sut/stop!  (fn [runner]
                                   (swap! stopped conj runner))]
          (runtime/on-load module {"alpha" {:when "FREQ=DAILY;BYHOUR=9"}})
          (runtime/on-config-change! module
           {"alpha" {:when "FREQ=DAILY;BYHOUR=9"}}
           {"alpha" {:when "FREQ=DAILY;BYHOUR=10"}})
          (should= [:runner-1] @stopped)
          (should= 2 (count @started)))))

    (it "stops the scheduler when the slice is removed"
      (let [stopped (atom nil)
            module  (sut/make {:root "/test/isaac"})]
        (with-redefs [sut/start! (fn [_] ::runner)
                      sut/stop!  (fn [runner]
                                   (reset! stopped runner))]
          (runtime/on-load module {"alpha" {:when "FREQ=DAILY;BYHOUR=9"}})
          (runtime/on-config-change! module
           {"alpha" {:when "FREQ=DAILY;BYHOUR=9"}}
           nil)
          (should= ::runner @stopped))))

     (it "leaves the scheduler alone when the slice is unchanged"
       (let [started (atom 0)
             stopped (atom 0)
             module  (sut/make {:root "/test/isaac"})
             slice   {"alpha" {:when "FREQ=DAILY;BYHOUR=9"}}]
        (with-redefs [sut/start! (fn [_]
                                   (swap! started inc)
                                   ::runner)
                      sut/stop!  (fn [_]
                                   (swap! stopped inc))]
          (runtime/on-load module slice)
           (runtime/on-config-change! module slice slice)
           (should= 1 @started)
           (should= 0 @stopped)))))

  (it "does not declare reach on cron jobs"
    (let [manifest (clojure.edn/read-string (slurp "resources/isaac-manifest.edn"))]
      (should-not (contains? (get-in manifest [:isaac.config/schema :cron :schema :value-spec :schema]) :reach))))

  (it "registers one shared-scheduler task per cron job"
    (let [scheduled (atom [])
          fake-scheduler {}
          cfg {:tz "America/Chicago"
               :cron {"nightly-cleanup" {:when "FREQ=DAILY;BYHOUR=3" :crew "main" :prompt "tidy up"}
                      "heartbeat"       {:when "FREQ=HOURLY;BYMINUTE=0,5,10,15,20,25,30,35,40,45,50,55" :crew "main" :prompt "ping"}}}]
      (nexus/register! [:scheduler] fake-scheduler)
      (with-redefs [scheduler-core/schedule! (fn [scheduler task]
                                               (swap! scheduled conj [scheduler (select-keys task [:id :trigger])])
                                               task)]
        (sut/start! {:cfg cfg :root "/test/isaac"}))
      (should= [[fake-scheduler {:id :cron/heartbeat :trigger {:kind :calendar :rule "FREQ=HOURLY;BYMINUTE=0,5,10,15,20,25,30,35,40,45,50,55" :zone "America/Chicago"}}]
                [fake-scheduler {:id :cron/nightly-cleanup :trigger {:kind :calendar :rule "FREQ=DAILY;BYHOUR=3" :zone "America/Chicago"}}]]
               @scheduled)))

  (it "cancels registered cron tasks on stop"
    (let [cancelled (atom [])
          fake-scheduler {}]
      (with-redefs [scheduler-core/cancel! (fn [scheduler id]
                                             (swap! cancelled conj [scheduler id]))]
        (sut/stop! {:scheduler fake-scheduler :task-ids [:cron/nightly-cleanup :cron/heartbeat]}))
      (should= [[fake-scheduler :cron/nightly-cleanup]
                [fake-scheduler :cron/heartbeat]]
               @cancelled)))

  (it "stamps cron guidance on dispatched charges"
    (let [built   (atom nil)
          routed  (atom nil)
          session  {:id "session-1"}]
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ opts]
                                                                 (should= {:kind :cron :name "health-check"} (:origin opts))
                                                                 session)
                    charge/build                               (fn [request]
                                                                 (reset! built request)
                                                                 {:charge/type :charge})
                    bridge/dispatch!                           (fn [c]
                                                                 (reset! routed c)
                                                                 {})]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         {:defaults {:frequencies {:crew "main"}}}
                         "health-check"
                         {:crew "main" :prompt "Run the health checkin."}
                         (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]")))
      (should= {:kind :cron :name "health-check"} (:origin @built))
      (should-not= null-comm/channel (:comm @built))
      (should (satisfies? comm/Comm (:comm @built)))
      (should= "Scheduled cron turn; the user may not see your reply." (:guidance @built))
      (should= {:charge/type :charge} @routed)))

  (defn- fire-health-check! [result]
    (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                  charge/build                               (fn [_] {:charge/type :charge})
                  bridge/dispatch!                           (fn [_] result)]
      (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                       {:defaults {:frequencies {:crew "main"}}}
                       "health-check"
                       {:crew "main" :prompt "Run the health checkin."}
                       (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]"))))

  (it "records an unavailable scheduled turn as failed with its reason"
    (fire-health-check! {:unavailable? true :reason :wall :ended-by :context-exhausted})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :failed
              :last-error  "provider unavailable (wall)"}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "records a replied turn missing two tool servers as degraded and notifies per job"
    (let [notices (atom [])
          result {:message {:content "Report delivered."}
                  :unavailable-tool-servers ["zeta" "alpha"]}]
      (with-redefs [attention/maybe-notify! (fn [cfg key content]
                                              (swap! notices conj [cfg key content]))]
        (fire-health-check! result)
        (fire-health-check! result))
      (should= {:last-run "2026-05-25T09:00:00-0700"
                :last-status :degraded
                :last-error "tool server unavailable: alpha, zeta"}
               (get (state/read-state "/test/isaac") "health-check"))
      (should= 2 (count @notices))
      (should= [:cron/job-degraded "health-check"] (second (first @notices)))
      (should-contain "alpha, zeta" (last (first @notices)))))

  (it "throttles degraded notices per job for one hour"
    (attention/clear-throttle!)
    (let [cfg {:attention {:notify {:comm :discord :target "boiler-room"}}}
          notices (atom [])
          now (java.time.Instant/parse "2026-05-25T09:00:00Z")]
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                    charge/build (fn [_] {:charge/type :charge})
                    bridge/dispatch! (fn [_] {:message {:content "Report."} :unavailable-tool-servers ["lens"]})
                    delivery-queue/enqueue! (fn [notice] (swap! notices conj notice))]
        (doseq [[job instant] [["health-check" now]
                               ["health-check" (.plusSeconds now 60)]
                               ["vault-sync" (.plusSeconds now 60)]
                               ["health-check" (.plusSeconds now 3600)]]]
          (binding [memory/*now* instant]
            (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                             cfg job {:crew "main" :prompt "Report."}
                             (java.time.ZonedDateTime/ofInstant instant (java.time.ZoneId/of "UTC")))))
        (should= 3 (count @notices))
        (should= [:discord :discord :discord] (mapv :comm @notices))
        (should-contain "health-check" (:content (first @notices)))
        (should-contain "vault-sync" (:content (second @notices)))
        (should-contain "1 more notice swallowed" (:content (last @notices))))
      (attention/clear-throttle!)))

  (it "leaves a failed turn failed even when tool servers are down"
    (let [notices (atom [])]
      (with-redefs [attention/maybe-notify! (fn [& args] (swap! notices conj args))]
        (fire-health-check! {:error :llm-error :message "provider exploded"
                             :unavailable-tool-servers ["lens"]}))
      (should= :failed (get-in (state/read-state "/test/isaac") ["health-check" :last-status]))
      (should= "provider exploded" (get-in (state/read-state "/test/isaac") ["health-check" :last-error]))
      (should= [] @notices)))

  (it "clears degraded state after a clean replied turn"
    (fire-health-check! {:message {:content "Report."} :unavailable-tool-servers ["lens"]})
    (fire-health-check! {:message {:content "All clear."}})
    (should= :succeeded (get-in (state/read-state "/test/isaac") ["health-check" :last-status]))
    (should-be-nil (get-in (state/read-state "/test/isaac") ["health-check" :last-error])))

  (it "records suspended silence as an unavailable empty assistant reply"
    (fire-health-check! {:unavailable? true :reason :silence :ended-by :suspended})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :failed
              :last-error  "provider unavailable (silence; empty assistant reply)"}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "records a provider error during a scheduled turn as failed with its message"
    (fire-health-check! {:error :llm-error :message "context length exceeded"})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :failed
              :last-error  "context length exceeded"}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "records a scheduled turn with no assistant reply as failed"
    (fire-health-check! {:response {:model "echo" :message {:role "assistant" :content ""}}})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :failed
              :last-error  "empty assistant reply"}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "records a turn held behind a busy session as deferred, not an empty reply"
    (fire-health-check! {:dispatched? false :reason :waiting-session :held-id "held-1"})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :deferred
              :last-error  nil
              :held-id     "held-1"}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "logs a held scheduled turn as deferred with its held id instead of failed"
    (fire-health-check! {:dispatched? false :reason :waiting-session :held-id "held-1"})
    (let [events (map :event @log/captured-logs)
          entry  (first (filter #(= :cron/job-deferred (:event %)) @log/captured-logs))]
      (should-not-contain :cron/job-failed events)
      (should= "health-check" (:job entry))
      (should= "held-1" (:held-id entry))
      (should= :waiting-session (:reason entry))))

  (describe "deferred completion"

    (defn- fire-deferred!
      "Fires watch-report on a busy session: dispatch! queues it as held-1.
       before-return runs inside dispatch! with the cron comm. Returns the comm."
      ([] (fire-deferred! (fn [_])))
      ([before-return]
       (let [cron-comm (atom nil)]
         (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                       charge/build                               (fn [request] {:charge/type :charge :comm (:comm request)})
                       bridge/dispatch!                           (fn [c]
                                                                    (reset! cron-comm (:comm c))
                                                                    (before-return (:comm c))
                                                                    {:dispatched? false :reason :waiting-session :held-id "held-1"})]
           (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                            {:defaults {:frequencies {:crew "main"}}}
                            "watch-report"
                            {:crew "main" :prompt "File the dawn watch." :comm "longwave" :to "captain"}
                            (java.time.ZonedDateTime/parse "2026-05-25T06:00:00-07:00[America/Phoenix]")))
         @cron-comm)))

    (defn- watch-state [] (get (state/read-state "/test/isaac") "watch-report"))
    (defn- events [] (map :event @log/captured-logs))
    (defn- entry [event] (last (filter #(= event (:event %)) @log/captured-logs)))
    (defn- delivered [] (map #(select-keys % [:comm :to :content]) (delivery-queue/list-pending)))

    (it "settles a deferred job as succeeded, delivers its reply and clears the held id when the queued turn ends"
      (let [cron-comm (fire-deferred!)]
        (should= :deferred (:last-status (watch-state)))
        (comm/on-turn-end cron-comm "session-1" {:response {:content "Dawn watch clear."}})
        (should= {:last-run    "2026-05-25T06:00:00-0700"
                  :last-status :succeeded
                  :last-error  nil}
                 (watch-state))
        (should= [{:comm "longwave" :to "captain" :content "Dawn watch clear."}] (delivered))
        (should= "held-1" (:held-id (entry :cron/job-succeeded)))
        (should= "watch-report" (:job (entry :cron/job-succeeded)))))

    (it "records a deferred job as failed with the queued turn's real outcome"
      (let [cron-comm (fire-deferred!)]
        (comm/on-turn-end cron-comm "session-1" {:error :llm-error :message "context length exceeded"})
        (should= {:last-run    "2026-05-25T06:00:00-0700"
                  :last-status :failed
                  :last-error  "context length exceeded"}
                 (watch-state))
        (should= [] (delivered))
        (should= {:job "watch-report" :outcome :error :message "context length exceeded" :held-id "held-1"}
                 (select-keys (entry :cron/job-failed) [:job :outcome :message :held-id]))
        (should-not-contain :cron/job-succeeded (events))))

    (it "records a deferred job as degraded when its queued turn replied without a tool server"
      (let [notices   (atom [])
            cron-comm (fire-deferred!)]
        (with-redefs [attention/maybe-notify! (fn [_ key content] (swap! notices conj [key content]))]
          (comm/on-turn-end cron-comm "session-1" {:response {:content "Dawn watch clear."}
                                                   :unavailable-tool-servers ["lens"]}))
        (should= {:last-run    "2026-05-25T06:00:00-0700"
                  :last-status :degraded
                  :last-error  "tool server unavailable: lens"}
                 (watch-state))
        (should= [{:comm "longwave" :to "captain" :content "Dawn watch clear."}] (delivered))
        (should= [[:cron/job-degraded "watch-report"]] (mapv first @notices))
        (should= "held-1" (:held-id (entry :cron/job-degraded)))
        (should-not-contain :cron/job-succeeded (events))))

    (it "gives the cron comm no outbound channel: a send fails permanently, never retried"
      (should= {:ok false :transient? false} (comm/send! (fire-deferred!) {:content "x"})))

    (it "settles a queued turn that ends before dispatch returns instead of leaving it deferred"
      (fire-deferred! #(comm/on-turn-end % "session-1" {:response {:content "Dawn watch clear."}}))
      (should= {:last-run    "2026-05-25T06:00:00-0700"
                :last-status :succeeded
                :last-error  nil}
               (watch-state))
      (should= 1 (count (delivered))))

    (it "ignores a turn end for a held id the job no longer tracks"
      (let [cron-comm (fire-deferred!)]
        (state/write-job-state! "/test/isaac" "watch-report" {:held-id "held-2"})
        (comm/on-turn-end cron-comm "session-1" {:response {:content "Stale."}})
        (should= :deferred (:last-status (watch-state)))
        (should= "held-2" (:held-id (watch-state)))
        (should= [] (delivered))))

    (it "settles each deferral once: a second turn end changes nothing"
      (let [cron-comm (fire-deferred!)]
        (comm/on-turn-end cron-comm "session-1" {:response {:content "Dawn watch clear."}})
        (state/write-job-state! "/test/isaac" "watch-report" {:last-status :deferred :held-id "held-1"})
        (comm/on-turn-end cron-comm "session-1" {:error :llm-error :message "late"})
        (should= :deferred (:last-status (watch-state)))
        (should= 1 (count (delivered)))))

    (it "clears a stale held id when a later tick succeeds"
      (state/write-job-state! "/test/isaac" "health-check" {:last-run    "2026-05-24T09:00:00-0700"
                                                            :last-status :deferred
                                                            :last-error  nil
                                                            :held-id     "held-0"})
      (fire-health-check! {:response {:content "Health is good."}})
      (should= {:last-run    "2026-05-25T09:00:00-0700"
                :last-status :succeeded
                :last-error  nil}
               (get (state/read-state "/test/isaac") "health-check")))

    (it "skips a tick while the job's previous deferred turn is still queued"
      (binding [turn-queue/*root* "/test/isaac"]
        (turn-queue/enqueue! {:id "held-0" :session "session-1" :input "x" :state :waiting-session}))
      (state/write-job-state! "/test/isaac" "health-check" {:last-status :deferred :held-id "held-0"})
      (let [dispatched (atom 0)]
        (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                      charge/build                               (fn [_] {:charge/type :charge})
                      bridge/dispatch!                           (fn [_] (swap! dispatched inc) {})]
          (should= {:skipped? true :held-id "held-0"}
                   (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                                    {:defaults {:frequencies {:crew "main"}}}
                                    "health-check"
                                    {:crew "main" :prompt "Run the health checkin."}
                                    (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]"))))
        (should= 0 @dispatched)
        (should= {:last-status :deferred :held-id "held-0"} (get (state/read-state "/test/isaac") "health-check"))
        (should= {:job "health-check" :held-id "held-0" :scheduled-at "2026-05-25T09:00:00-0700"}
                 (select-keys (entry :cron/job-skipped) [:job :held-id :scheduled-at]))
        (should-not-contain :cron/job-fired (events))))

    (it "skips a tick while the previous deferred turn is running"
      (binding [turn-queue/*root* "/test/isaac"]
        (turn-queue/enqueue! {:id "held-0" :session "session-1" :input "x" :state :running}))
      (state/write-job-state! "/test/isaac" "health-check" {:last-status :deferred :held-id "held-0"})
      (should= {:skipped? true :held-id "held-0"} (fire-health-check! {:response {:content "x"}})))

    (it "fires again once the previous deferred turn has finished, logging how it ended"
      (binding [turn-queue/*root* "/test/isaac"]
        (turn-queue/enqueue! {:id "held-0" :session "session-1" :input "x" :state :finished :outcome :ok}))
      (state/write-job-state! "/test/isaac" "health-check" {:last-status :deferred :held-id "held-0"})
      (fire-health-check! {:response {:content "Health is good."}})
      (should= :succeeded (:last-status (get (state/read-state "/test/isaac") "health-check")))
      (should= {:job "health-check" :held-id "held-0" :state :finished :outcome :ok}
               (select-keys (entry :cron/held-settled) [:job :held-id :state :outcome]))
      (should-not-contain :cron/job-skipped (events)))

    (it "logs each fire with its job, session and scheduled time, and each direct success"
      (fire-health-check! {:response {:content "Health is good."}})
      (should= {:job "health-check" :session "session-1" :scheduled-at "2026-05-25T09:00:00-0700"}
               (select-keys (entry :cron/job-fired) [:job :session :scheduled-at]))
      (should= {:job "health-check" :held-id nil}
               (select-keys (entry :cron/job-succeeded) [:job :held-id]))
      (should-not-contain :cron/job-failed (events)))

    (it "does not log success for a failed fire"
      (fire-health-check! {:error :llm-error :message "boom"})
      (should-contain :cron/job-fired (events))
      (should-not-contain :cron/job-succeeded (events)))

    ;; After a restart the live comm is gone: the queued turn still runs,
    ;; and isaac-agent stores its final reply on the turn record
    ;; (experiments/turn-reply-persist). The next tick delivers it.
    (defn- held-record! [record]
      (binding [turn-queue/*root* "/test/isaac"]
        (turn-queue/enqueue! (merge {:session "session-1" :input "File the dawn watch."} record))))

    (defn- deferred-at-dawn! [held-id]
      (state/write-job-state! "/test/isaac" "watch-report" {:last-run    "2026-05-25T06:00:00-0700"
                                                            :last-status :deferred
                                                            :last-error  nil
                                                            :held-id     held-id}))

    (defn- tick-watch! [result]
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                    charge/build                               (fn [_] {:charge/type :charge})
                    bridge/dispatch!                           (fn [_] result)]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         {:defaults {:frequencies {:crew "main"}}}
                         "watch-report"
                         {:crew "main" :prompt "File the dawn watch." :comm "longwave" :to "captain"}
                         (java.time.ZonedDateTime/parse "2026-05-25T06:30:00-07:00[America/Phoenix]"))))

    (defn- contents [] (map :content (delivered)))

    (it "delivers the reply a held turn stored after a restart, marks it succeeded and clears the id, then fires"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Dawn watch clear." "Half-hour watch clear."]) (frequencies (contents)))
      (should-contain {:comm "longwave" :to "captain" :content "Dawn watch clear."} (delivered))
      (should= ["held-0" nil] (map :held-id (filter #(= :cron/job-succeeded (:event %)) @log/captured-logs)))
      (should= {:job "watch-report" :held-id "held-0" :state :finished :outcome :ok :delivered? true}
               (select-keys (entry :cron/held-settled) [:job :held-id :state :outcome :delivered?]))
      (should= {:last-run    "2026-05-25T06:30:00-0700"
                :last-status :succeeded
                :last-error  nil}
               (watch-state)))

    (it "settles the stored reply against the deferred tick's own run"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at-dawn! "held-0")
      (let [writes (atom [])
            write! state/update-job-state!]
        (with-redefs [state/update-job-state! (fn [root job f] (swap! writes conj (f {})) (write! root job f))]
          (tick-watch! {:response {:content "Half-hour watch clear."}}))
        (should= "2026-05-25T06:00:00-0700" (:last-run (first @writes)))
        (should= :succeeded (:last-status (first @writes)))))

    (it "delivers a stored reply exactly once across two ticks"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (tick-watch! {:response {:content "Hour watch clear."}})
      (should= 1 (count (filter #{"Dawn watch clear."} (contents))))
      (should= 1 (count (filter #(= :cron/held-settled (:event %)) @log/captured-logs)))
      (should-not-contain :held-id (watch-state)))

    (it "does not deliver a stored reply the live comm already settled"
      (held-record! {:id "held-1" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (let [cron-comm (fire-deferred!)]
        (comm/on-turn-end cron-comm "session-1" {:response {:content "Dawn watch clear."}})
        (tick-watch! {:response {:content "Half-hour watch clear."}})
        (should= (frequencies ["Dawn watch clear." "Half-hour watch clear."]) (frequencies (contents)))
        (should-not-contain :cron/held-settled (events))))

    (it "settles a held turn that ended in error after a restart as failed with its reason"
      (held-record! {:id "held-0" :state :finished :outcome :error :reason "context length exceeded" :reply "partial"})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= {:job "watch-report" :outcome :error :message "context length exceeded" :held-id "held-0"}
               (select-keys (entry :cron/job-failed) [:job :outcome :message :held-id]))
      (should= false (:delivered? (entry :cron/held-settled)))
      (should= (frequencies ["Half-hour watch clear."]) (frequencies (contents))))

    (it "does not settle a held turn parked as suspended, even with an error outcome"
      (held-record! {:id "held-0" :state :suspended :outcome :error :reason "weather"})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should-not-contain :cron/job-failed (events)))

    (it "follows a boot resume to the record that carries the reply"
      (held-record! {:id "held-0" :state :finished :outcome :interrupted :resumed-by "held-0r"})
      (held-record! {:id "held-0r" :state :finished :outcome :ok :reply "Dawn watch clear." :resumes "held-0"})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Dawn watch clear." "Half-hour watch clear."]) (frequencies (contents))))

    (it "skips while the resumed turn is still running"
      (held-record! {:id "held-0" :state :finished :outcome :interrupted :resumed-by "held-0r"})
      (held-record! {:id "held-0r" :state :running :resumes "held-0"})
      (deferred-at-dawn! "held-0")
      (should= {:skipped? true :held-id "held-0"} (tick-watch! {:response {:content "x"}}))
      (should= [] (contents)))

    (it "follows a coalesced turn to the record that carries the reply"
      (held-record! {:id "held-0" :state :finished :outcome :ok :merged-into "c-1"})
      (held-record! {:id "c-1" :state :finished :outcome :ok :reply "Both answered."})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Both answered." "Half-hour watch clear."]) (frequencies (contents))))

    (it "stops following a pointer cycle and fires without delivering"
      (held-record! {:id "held-0" :state :finished :outcome :interrupted :resumed-by "held-0b"})
      (held-record! {:id "held-0b" :state :finished :outcome :interrupted :resumed-by "held-0"})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Half-hour watch clear."]) (frequencies (contents)))
      (should= false (:delivered? (entry :cron/held-settled)))
      (should-not-contain :cron/job-failed (events)))

    (it "follows up to four pointers"
      (held-record! {:id "h0" :state :finished :outcome :interrupted :resumed-by "h1"})
      (held-record! {:id "h1" :state :finished :outcome :interrupted :resumed-by "h2"})
      (held-record! {:id "h2" :state :finished :outcome :interrupted :resumed-by "h3"})
      (held-record! {:id "h3" :state :finished :outcome :interrupted :resumed-by "h4"})
      (held-record! {:id "h4" :state :finished :outcome :ok :reply "Fourth time lucky."})
      (deferred-at-dawn! "h0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Fourth time lucky." "Half-hour watch clear."]) (frequencies (contents))))

    (it "does not follow a fifth pointer"
      (held-record! {:id "h0" :state :finished :outcome :interrupted :resumed-by "h1"})
      (held-record! {:id "h1" :state :finished :outcome :interrupted :resumed-by "h2"})
      (held-record! {:id "h2" :state :finished :outcome :interrupted :resumed-by "h3"})
      (held-record! {:id "h3" :state :finished :outcome :interrupted :resumed-by "h4"})
      (held-record! {:id "h4" :state :finished :outcome :interrupted :resumed-by "h5"})
      (held-record! {:id "h5" :state :finished :outcome :ok :reply "Too far."})
      (deferred-at-dawn! "h0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Half-hour watch clear."]) (frequencies (contents))))

    (it "fires without delivering when the held turn was absorbed into a running turn"
      (held-record! {:id "held-0" :state :absorbed :outcome :ok})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Half-hour watch clear."]) (frequencies (contents)))
      (should= {:state :absorbed :delivered? false}
               (select-keys (entry :cron/held-settled) [:state :delivered?])))

    ;; Delivered replies leave the turn record. A weather park keeps the job
    ;; deferred until the agent settles the record, regardless of its age.
    (defn- deferred-at! [last-run held-id]
      (state/write-job-state! "/test/isaac" "watch-report" (cond-> {:last-status :deferred :last-error nil :held-id held-id}
                                                             last-run (assoc :last-run last-run))))

    (defn- read-record [id] (binding [turn-queue/*root* "/test/isaac"] (turn-queue/read-held id)))

    (it "drops the delivered reply from the turn record, keeping its length"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (let [record (read-record "held-0")]
        (should-not-contain :reply record)
        (should= :delivered (:reply-cleared record))
        (should= 17 (:reply-chars record))))

    (it "drops the reply from the record the resume pointer led to"
      (held-record! {:id "held-0" :state :finished :outcome :interrupted :resumed-by "held-0r"})
      (held-record! {:id "held-0r" :state :finished :outcome :ok :reply "Dawn watch clear." :resumes "held-0"})
      (deferred-at-dawn! "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= :delivered (:reply-cleared (read-record "held-0r")))
      (should-not-contain :reply (read-record "held-0r"))
      (should-not-contain :reply-cleared (read-record "held-0")))

    (it "keeps the stored reply when the settle lost the race for the held id"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at-dawn! "held-0")
      (with-redefs-fn {#'sut/settle-deferred! (fn [& _] nil)}
        #(tick-watch! {:response {:content "Half-hour watch clear."}}))
      (should= "Dawn watch clear." (:reply (read-record "held-0"))))

    (it "leaves an error record it settled untouched"
      (held-record! {:id "held-0" :state :finished :outcome :error :reason "context length exceeded" :reply "partial"})
      (deferred-at-dawn! "held-0")
      (let [before (read-record "held-0")]
        (tick-watch! {:response {:content "Half-hour watch clear."}})
        (should= before (read-record "held-0"))))

    (it "skips a tick during a short weather park"
      (held-record! {:id "held-0" :state :suspended :outcome :ok})
      (deferred-at! "2026-05-25T06:00:01-0700" "held-0")
      (should= {:skipped? true :held-id "held-0"} (tick-watch! {:response {:content "x"}}))
      (should= [] (contents))
      (should-contain :cron/job-skipped (events))
      (should-not-contain :cron/held-settled (events))
      (should= "held-0" (:held-id (watch-state))))

    (it "keeps a parked held turn past thirty minutes without firing a new tick"
      (held-record! {:id "held-0" :state :suspended :outcome :ok})
      (deferred-at! "2026-05-25T06:00:00-0700" "held-0")
      (should= {:skipped? true :held-id "held-0"}
               (tick-watch! {:response {:content "Half-hour watch clear."}}))
      (should= [] (contents))
      (should= :deferred (:last-status (watch-state)))
      (should= "held-0" (:held-id (watch-state)))
      (should-not-contain :cron/held-settled (events)))

    (it "keeps a parked held turn even when its deferral time is unreadable"
      (held-record! {:id "held-0" :state :suspended :outcome :ok})
      (deferred-at! nil "held-0")
      (should= {:skipped? true :held-id "held-0"}
               (tick-watch! {:response {:content "Half-hour watch clear."}}))
      (deferred-at! "dawn-ish" "held-0")
      (should= {:skipped? true :held-id "held-0"}
               (tick-watch! {:response {:content "Hour watch clear."}}))
      (should= [] (contents))
      (should= "held-0" (:held-id (watch-state))))

    (it "settles a young finished held turn rather than waiting on it"
      (held-record! {:id "held-0" :state :finished :outcome :ok :reply "Dawn watch clear."})
      (deferred-at! "2026-05-25T06:20:00-0700" "held-0")
      (tick-watch! {:response {:content "Half-hour watch clear."}})
      (should= (frequencies ["Dawn watch clear." "Half-hour watch clear."]) (frequencies (contents))))

    (it "settles a deferred job end-to-end: a real busy session, queue, worker and grover"
      (grover/install-test-fixture!)
      (grover/enqueue! [{:type "text" :content "Dawn watch clear." :model "echo"}])
      (let [ss  (store/create "/test/isaac")
            cfg {:defaults  {:frequencies {:crew "main"} :crew {:model "grover"}}
                 :crew      {"main" {:model :grover :soul "You are Atticus."}}
                 :models    {"grover" {:model "echo" :provider :grover :context-window 32768}}
                 :providers {:grover {:api :grover :auth "none"}}}
            job {:crew "main" :prompt "File the dawn watch." :comm "longwave" :to "captain"
                 :session "watch" :create :never}]
        (nexus/register! [:sessions :store] ss)
        (config/dangerously-install-config! cfg "spec")
        (try
          (store/open-session! ss "watch" {:crew "main" :config cfg})
          (should (store/mark-in-flight! ss "watch"))
          (let [result (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job
                                        (java.time.ZonedDateTime/parse "2026-05-25T06:00:00-07:00[America/Phoenix]"))
                held   (:held-id result)]
            (should= :waiting-session (:reason result))
            (should= {:last-status :deferred :held-id held} (select-keys (watch-state) [:last-status :held-id]))
            (store/clear-in-flight! ss "watch")
            (binding [turn-queue/*root* "/test/isaac"]
              (worker/tick! {:now (java.time.Instant/parse "2026-05-25T13:00:01Z")})
              (worker/await-idle! 10000)
              (should= :finished (:state (turn-queue/read-held held))))
            (should= {:last-run    "2026-05-25T06:00:00-0700"
                      :last-status :succeeded
                      :last-error  nil}
                     (watch-state))
            (should= [{:comm "longwave" :to "captain" :content "Dawn watch clear."}] (delivered)))
          (finally (config/dangerously-install-config! nil "spec")))))

    ;; experiments/weather-resume-close: a held turn that parks on weather has
    ;; not ended. Cron keeps the job deferred; the agent's weather resume
    ;; finishes the record with the reply, and the next tick delivers it.
    (it "keeps a deferred job waiting when its queued turn parks on weather"
      (let [cron-comm (fire-deferred!)]
        (comm/on-turn-end cron-comm "session-1" {:stopReason "suspended" :ended-by :provider-unavailable
                                                 :unavailable? true :reason :wall})
        (should= {:last-run    "2026-05-25T06:00:00-0700"
                  :last-status :deferred
                  :last-error  nil
                  :held-id     "held-1"}
                 (watch-state))
        (should= [] (delivered))
        (should-not-contain :cron/job-failed (events))))

    (it "keeps waiting on a park that ends before the deferral is recorded"
      (fire-deferred! (fn [c] (comm/on-turn-end c "session-1" {:stopReason "suspended" :unavailable? true :reason :wall})))
      (should= {:last-status :deferred :held-id "held-1"} (select-keys (watch-state) [:last-status :held-id]))
      (should-not-contain :cron/job-failed (events)))

    (it "preserves the first reply after a weather outage exceeds thirty minutes"
      (grover/install-test-fixture!)
      (grover/enqueue! [{:type "unavailable" :reason "wall" :retry-after-ms 60000 :model "echo"}
                        {:type "text" :content "First watch." :model "echo"}
                        {:type "text" :content "Second watch." :model "echo"}])
      (let [ss (store/create "/test/isaac")
            cfg {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}
                 :crew {"main" {:model :grover :soul "You are Atticus."}}
                 :models {"grover" {:model "echo" :provider :grover :context-window 32768}}
                 :providers {:grover {:api :grover :auth "none"}}}
            job {:crew "main" :prompt "File the watch." :comm "longwave" :to "captain"
                 :session "watch" :create :never}
            at #(java.time.ZonedDateTime/parse (str "2026-05-25T" % "-07:00[America/Phoenix]"))]
        (nexus/register! [:sessions :store] ss)
        (config/dangerously-install-config! cfg "spec")
        (try
          (store/open-session! ss "watch" {:crew "main" :config cfg})
          (should (store/mark-in-flight! ss "watch"))
          (let [first-id (:held-id (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "06:00:00")))]
            (store/clear-in-flight! ss "watch")
            (binding [turn-queue/*root* "/test/isaac"]
              (worker/tick! {:now (java.time.Instant/parse "2026-05-25T13:00:01Z")})
              (worker/await-idle! 10000)
              (should= :suspended (:state (turn-queue/read-held first-id))))
            (let [second-result (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "06:31:00"))
                  second-id (:held-id second-result)
                  status-after-second (:last-status (watch-state))
                  marker-after-second (store/get-turn-marker ss "watch")]
              (binding [turn-queue/*root* "/test/isaac"]
                (when second-id
                  (worker/tick! {:now (java.time.Instant/parse "2026-05-25T13:31:01Z")})
                  (worker/await-idle! 10000))
                (when-let [retry-at (:retry-at (store/get-turn-marker ss "watch"))]
                  (worker/sweep-tick! {:now (.plusSeconds (java.time.Instant/parse retry-at) 1)})))
              (when (= :finished (:state (read-record first-id)))
                (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "07:02:00")))
              (should= {:skipped? true :held-id first-id} second-result)
              (should= :deferred status-after-second)
              (should= first-id (:turn-id marker-after-second))
              (should= :finished (:state (read-record first-id)))
              (should= first-id second-id)
              (should= 1 (count (filter #{"First watch."} (contents))))
              (should= 1 (count (filter #{"Second watch."} (contents))))
              (should= :delivered (:reply-cleared (read-record first-id)))
              (should-not-contain :held-id (watch-state))
              (should-not-contain :cron/job-failed (events))))
          (finally (grover/reset-queue!)
                   (config/dangerously-install-config! nil "spec")))))

    (it "delivers a parked held turn's reply once after the weather resume, end-to-end"
      (grover/install-test-fixture!)
      (grover/enqueue! [{:type "unavailable" :reason "wall" :retry-after-ms 60000 :model "echo"}
                        {:type "text" :content "Dawn watch clear." :model "echo"}
                        {:type "text" :content "Half-hour watch clear." :model "echo"}
                        {:type "text" :content "Hour watch clear." :model "echo"}])
      (let [ss  (store/create "/test/isaac")
            cfg {:defaults  {:frequencies {:crew "main"} :crew {:model "grover"}}
                 :crew      {"main" {:model :grover :soul "You are Atticus."}}
                 :models    {"grover" {:model "echo" :provider :grover :context-window 32768}}
                 :providers {:grover {:api :grover :auth "none"}}}
            job {:crew "main" :prompt "File the dawn watch." :comm "longwave" :to "captain"
                 :session "watch" :create :never}
            at  #(java.time.ZonedDateTime/parse (str "2026-05-25T" % "-07:00[America/Phoenix]"))
            dawn-count #(count (filter #{"Dawn watch clear."} (contents)))]
        (nexus/register! [:sessions :store] ss)
        (config/dangerously-install-config! cfg "spec")
        (try
          (store/open-session! ss "watch" {:crew "main" :config cfg})
          (should (store/mark-in-flight! ss "watch"))
          (let [held (:held-id (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "06:00:00")))]
            (store/clear-in-flight! ss "watch")
            (binding [turn-queue/*root* "/test/isaac"]
              (worker/tick! {:now (java.time.Instant/parse "2026-05-25T13:00:01Z")})
              (worker/await-idle! 10000)
              (should= :suspended (:state (turn-queue/read-held held))))
            (should= {:last-status :deferred :held-id held} (select-keys (watch-state) [:last-status :held-id]))
            (should= {:skipped? true :held-id held}
                     (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "06:10:00")))
            ;; The park stamps its retry time from the wall clock; sweep just after it.
            (binding [turn-queue/*root* "/test/isaac"]
              (worker/sweep-tick! {:now (.plusSeconds (java.time.Instant/parse (:retry-at (store/get-turn-marker ss "watch"))) 1)})
              (should= :finished (:state (turn-queue/read-held held))))
            (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "06:30:00"))
            (should= 1 (dawn-count))
            (should-contain {:comm "longwave" :to "captain" :content "Dawn watch clear."} (delivered))
            (should= :delivered (:reply-cleared (read-record held)))
            (#'sut/fire-job! {:root "/test/isaac"} cfg "watch-report" job (at "07:00:00"))
            (should= 1 (dawn-count))
            (should= (frequencies ["Dawn watch clear." "Half-hour watch clear." "Hour watch clear."])
                     (frequencies (contents))))
          (finally (config/dangerously-install-config! nil "spec"))))))

  (it "records a nested echo reply as succeeded and clears a previous failure"
    (state/write-job-state! "/test/isaac" "health-check" {:last-run    "2026-05-24T09:00:00-0700"
                                                          :last-status :failed
                                                          :last-error  "provider wall"})
    (fire-health-check! {:response {:model "echo" :message {:role "assistant" :content "Health is good."}}})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :succeeded
              :last-error  nil}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "enqueues delivery when a cron job names a comm and recipient"
    (let [enqueued (atom nil)]
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                    charge/build                               (fn [_] {:charge/type :charge})
                    bridge/dispatch!                           (fn [_] {:message {:content "Dawn watch clear."}})
                    delivery-queue/enqueue!                      (fn [record]
                                                                 (reset! enqueued record)
                                                                 record)]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         {:defaults {:frequencies {:crew "main"}}}
                         "watch-report"
                         {:crew   "main"
                          :prompt "File the dawn watch."
                          :comm   "longwave"
                          :to     "captain"}
                         (java.time.ZonedDateTime/parse "2026-05-25T06:00:00-07:00[America/Phoenix]")))
      (should= {:comm    "longwave"
                :target  "captain"
                :to      "captain"
                :content "Dawn watch clear."}
               (select-keys @enqueued [:comm :target :to :content]))))

  (it "fire-job! enqueues delivery end-to-end with grover"
    (grover/install-test-fixture!)
    (grover/enqueue! [{:type "text" :content "Dawn watch clear." :model "echo"}])
    (nexus/register! [:sessions :store] (store/create "/test/isaac"))
    (let [cfg {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}
               :crew     {"main" {:model :grover :soul "You are Atticus."}}
               :models   {"grover" {:model "echo" :provider :grover :context-window 32768}}
               :providers {:grover {:api :grover :auth "none"}}}]
      ;; resolve-behavior reads the installed snapshot, not the cfg passed in.
      (config/dangerously-install-config! cfg "spec")
      (try
        (#'sut/fire-job! {:root "/test/isaac"}
                         cfg
                         "watch-report"
                         {:crew   "main"
                          :prompt "File the dawn watch."
                          :comm   "longwave"
                          :to     "captain"}
                         (java.time.ZonedDateTime/parse "2026-05-25T06:00:00-07:00[America/Phoenix]"))
        (finally (config/dangerously-install-config! nil "spec")))
      (should= 1 (count (delivery-queue/list-pending)))))

  (it "maybe-enqueue-delivery! writes a pending record for targeted jobs"
    (#'sut/maybe-enqueue-delivery! {:comm "longwave" :to "captain"}
                                   {:message {:content "Dawn watch clear."}})
    (should= 1 (count (delivery-queue/list-pending)))
    (should= {:comm    "longwave"
              :target  "captain"
              :to      "captain"
              :content "Dawn watch clear."}
             (select-keys (first (delivery-queue/list-pending))
                          [:comm :target :to :content])))

  (it "does not enqueue delivery for untargeted cron jobs"
    (let [enqueued (atom false)]
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [_ _] {:id "session-1"})
                    charge/build                               (fn [_] {:charge/type :charge})
                    bridge/dispatch!                           (fn [_] {:message {:content "Hull nominal."}})
                    delivery-queue/enqueue!                      (fn [_]
                                                                 (reset! enqueued true))]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         {:defaults {:frequencies {:crew "main"}}}
                         "hull-check"
                         {:crew "main" :prompt "Tally the hull stress gauges."}
                         (java.time.ZonedDateTime/parse "2026-05-25T13:00:00-07:00[America/Phoenix]")))
      (should= false @enqueued))))
