(ns isaac.cron.cli
  (:require
    [clojure.string :as str]
    [isaac.agent.tool.memory :as memory]
    [isaac.cron.rules :as rules]
    [isaac.cron.state :as state]
    [isaac.foundation.cli.api :as cli]
    [isaac.foundation.config.loader :as loader])
  (:import
    (java.time ZoneId ZonedDateTime)
    (java.time.format DateTimeFormatter)))

(def ^:private time-format (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm z"))

(defn list-jobs [cfg now]
  (let [zone (or (:tz cfg) (str (ZoneId/systemDefault)))
        statuses (when (seq (:cron cfg)) (state/read-state (or (:root cfg) (loader/root))))
        rows (for [[name job] (sort-by (comp str key) (:cron cfg))]
               (let [label (if-let [rule (:when job)] rule (str "at " (:at job)))
                     next-run (rules/next-fire job zone now)]
                 [(clojure.core/name name) label
                  (if next-run (.format (ZonedDateTime/ofInstant next-run (ZoneId/of zone)) time-format) "none")
                  (or (some-> (get-in statuses [(clojure.core/name name) :last-status]) clojure.core/name) "-")]))]
    (if (seq rows)
      (let [rows (cons ["NAME" "WHEN" "NEXT" "LAST"] rows)
            name-width (+ 2 (apply max (map (comp count first) rows)))
            when-width (+ 2 (apply max (map (comp count second) rows)))
            next-width (+ 2 (apply max (map (comp count #(nth % 2)) rows)))]
        (map (fn [[name label next-run last-status]]
               (str (format (str "%-" name-width "s%-" when-width "s%-" next-width "s") name label next-run) last-status)) rows))
      ["No cron jobs."])))

(defmethod cli/run :cron [_ opts]
  (if (= ["list"] (vec (:_raw-args opts)))
    (let [cfg (:config opts)]
      (doseq [row (list-jobs cfg (memory/now))] (println row))
      0)
    (do (binding [*out* *err*] (println "Usage: isaac cron list")) 1)))

(defmethod cli/option-spec :cron [_] [])
(defmethod cli/subcommands :cron [_] [{:name "list" :summary "List jobs, next run and last status"}])
