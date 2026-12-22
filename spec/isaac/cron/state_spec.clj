(ns isaac.cron.state-spec
  (:require
    [isaac.cron.state :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all]))

(describe "cron state"

  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (around [example]
    (nexus/-with-nexus {:root "/test/isaac" :fs (fs/mem-fs)}
      (example)))

  (it "returns an empty state map when the file does not exist"
    (should= {} (sut/read-state)))

  (it "reads and writes explicit root paths"
    (sut/write-job-state! "/test/other-isaac" "heartbeat" {:last-status :succeeded})
    (should= {"heartbeat" {:last-status :succeeded}}
             (sut/read-state "/test/other-isaac")))

  (it "writes job status to cron.edn"
    (sut/write-job-state! "health-check" {:last-run    "2026-04-21T09:00:00-0500"
                                           :last-status :succeeded})
    (should= {"health-check" {:last-run    "2026-04-21T09:00:00-0500"
                               :last-status :succeeded}}
             (sut/read-state)))

  (it "merges updates into existing job state"
    (sut/write-job-state! "health-check" {:last-run    "2026-04-21T09:00:00-0500"
                                          :last-status :failed
                                          :last-error  "boom"})
    (sut/write-job-state! "health-check" {:last-status :succeeded
                                          :last-error  nil})
    (should= {"health-check" {:last-run    "2026-04-21T09:00:00-0500"
                                :last-status :succeeded
                                :last-error  nil}}
             (sut/read-state)))

  (it "keeps both jobs when a completion and a scheduler tick write concurrently"
    (let [completion-ready (promise)
          finish-completion (promise)
          tick-ready       (promise)
          tick-done        (promise)
          complete         (future (sut/update-job-state!
                                      "/test/isaac" "dawn-watch"
                                      (fn [_]
                                        (deliver completion-ready true)
                                        (deref finish-completion 5000 ::timeout)
                                        {:last-status :succeeded})))
          tick             (Thread. (bound-fn []
                                      (deliver tick-ready true)
                                      (sut/write-job-state! "/test/isaac" "hull-check" {:last-status :deferred})
                                      (deliver tick-done true)))]
      (try
        (should= true (deref completion-ready 1000 ::timeout))
        (.start tick)
        (should= true (deref tick-ready 1000 ::timeout))
        ;; Let the tick reach the locked write, or finish its write if there is no lock.
        (let [deadline (+ (System/nanoTime) 1000000000)]
          (loop []
            (when (and (not (realized? tick-done))
                       (not= Thread$State/BLOCKED (.getState tick))
                       (< (System/nanoTime) deadline))
              (Thread/yield)
              (recur))))
        (should (or (realized? tick-done) (= Thread$State/BLOCKED (.getState tick))))
        (finally
          (deliver finish-completion true)))
      (should-not= ::timeout (deref complete 1000 ::timeout))
      (should= true (deref tick-done 1000 ::timeout))
      (should= {"dawn-watch" {:last-status :succeeded}
                "hull-check" {:last-status :deferred}}
               (sut/read-state))))

  (it "uses the installed runtime fs without binding a thread-local fs"
    (let [mem (fs/mem-fs)]
      (nexus/-with-nexus {:root "/test/isaac" :fs mem}
        (sut/write-job-state! "health-check" {:last-status :succeeded})
        (should= {"health-check" {:last-status :succeeded}}
                 (sut/read-state))))))
