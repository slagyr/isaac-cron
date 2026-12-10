(ns isaac.cron.service-spec
  (:require
    [isaac.agent.bridge.core :as bridge]
    [isaac.agent.charge :as charge]
    [isaac.agent.comm.delivery.queue :as delivery-queue]
    [isaac.agent.comm.null :as null-comm]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.context :as session-ctx]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.tool.registry :as tool-registry]
    [isaac.cron.service :as sut]
    [isaac.cron.state :as state]
    [isaac.foundation.config.api :as config]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.runtime :as runtime]
    [isaac.foundation.fs :as fs]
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
      (should= null-comm/channel (:comm @built))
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

  (it "records a nested echo reply as succeeded and clears a previous failure"
    (state/write-job-state! "/test/isaac" "health-check" {:last-run    "2026-05-24T09:00:00-0700"
                                                          :last-status :failed
                                                          :last-error  "provider wall"})
    (fire-health-check! {:response {:model "echo" :message {:role "assistant" :content "Health is good."}}})
    (should= {:last-run    "2026-05-25T09:00:00-0700"
              :last-status :succeeded
              :last-error  nil}
             (get (state/read-state "/test/isaac") "health-check")))

  (it "fails before creating a session when two required tools are missing"
    (let [created (atom false)
          dispatched (atom false)
          job {:crew "main" :prompt "Report" :requires [:lens/* :fs/write :fs/read]}
          cfg {:crew {"main" {:tools {:allow [:fs/read :lens/*]}}}}]
      (tool-registry/register! {:name "fs__read"})
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [& _] (reset! created true))
                    bridge/dispatch! (fn [& _] (reset! dispatched true))]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         cfg "morning-report" job
                         (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]")))
      (should= false @created)
      (should= false @dispatched)
      (should= {:last-run "2026-05-25T09:00:00-0700"
                :last-status :failed
                :last-error "required tools unavailable: lens/*, fs/write"}
               (get (state/read-state "/test/isaac") "morning-report"))))

  (it "does not count a registered tool denied to this crew"
    (tool-registry/register! {:name "fs__write"})
    (with-redefs [session-ctx/create-with-resolved-behavior! (fn [& _] (throw (ex-info "session created" {})))]
      (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                       {:crew {"main" {:tools {:allow [:fs/read]}}}}
                       "morning-report" {:crew "main" :prompt "Report" :requires [:fs/write]}
                       (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]")))
    (should= "required tools unavailable: fs/write"
             (:last-error (get (state/read-state "/test/isaac") "morning-report"))))

  (it "accepts a namespace requirement when one permitted tool is offered"
    (let [job {:crew "main" :prompt "Report" :requires [:lens/*]}
          cfg {:crew {"main" {:tools {:allow [:lens/*]}}}}]
      (tool-registry/register! {:name "lens__query"})
      (with-redefs [session-ctx/create-with-resolved-behavior! (fn [& _] {:id "session-1"})
                    charge/build (fn [_] {:charge/type :charge})
                    bridge/dispatch! (fn [_] {:message {:content "Report posted"}})]
        (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                         cfg "morning-report" job
                         (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]")))
      (should= :succeeded (:last-status (get (state/read-state "/test/isaac") "morning-report")))))

  (it "does not resolve tools before firing a job without requirements"
    (with-redefs [tool-registry/ensure-policy-tools! (fn [& _] (throw (ex-info "unexpected tool resolution" {})))
                  tool-registry/all-tools (fn [& _] (throw (ex-info "unexpected tool listing" {})))
                  session-ctx/create-with-resolved-behavior! (fn [& _] {:id "session-1"})
                  charge/build (fn [_] {:charge/type :charge})
                  bridge/dispatch! (fn [_] {:message {:content "Done"}})]
      (#'sut/fire-job! {:root "/test/isaac" :session-store (store/create "/test/isaac")}
                       {:crew {"main" {:tools {:allow [:fs/read]}}}}
                       "morning-report" {:crew "main" :prompt "Report"}
                       (java.time.ZonedDateTime/parse "2026-05-25T09:00:00-07:00[America/Phoenix]")))
    (should= :succeeded (:last-status (get (state/read-state "/test/isaac") "morning-report"))))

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
