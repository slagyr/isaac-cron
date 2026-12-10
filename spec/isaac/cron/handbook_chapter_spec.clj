(ns isaac.cron.handbook-chapter-spec
  "Lint for isaac.cron's own handbook chapter (isaac-lp5y): every backtick
   `config:<dotted.path>` reference (no angle-bracket placeholder inside the
   path) must resolve against the composed config schema, and the word
   right after `isaac ` in every `isaac <command>` invocation must name a
   registered top-level CLI command. Keep both literal and real when you
   edit this file — this lint fails the build once either drifts from what
   Isaac actually exposes. `<placeholder>` shapes are intentionally
   skipped. Mirrors isaac.foundation.handbook-chapter-spec."
  (:require
    [clojure.edn :as edn]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [isaac.foundation.config.schema-compose :as schema-compose]
    [isaac.foundation.config.schema.resolve :as schema-resolve]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.module.discovery :as discovery]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all]))

(def ^:private chapter-resource "isaac/cron/handbook.md")

(defn- chapter-text []
  (some-> (io/resource chapter-resource) slurp))

(defn- config-refs
  "Backtick `config:<path>` references in `text`, skipping `<placeholder>`
   shapes (any reference whose path still contains an angle bracket)."
  [text]
  (->> (re-seq #"`config:([^`]+)`" text)
       (map second)
       (remove #(str/includes? % "<"))
       distinct))

(defn- cli-commands-mentioned
  "The word immediately following `isaac ` wherever it appears — inline
   code, fenced examples, or plain prose — for every top-level `isaac
   <command>` invocation in `text`."
  [text]
  (->> (re-seq #"isaac\s+([a-zA-Z][a-zA-Z0-9_-]*)" text)
       (map second)
       distinct))

(defn- known-cli-commands
  "Top-level command names contributed to the :isaac/cli berth by every
   module in `index` (foundation + agent + cron, via the builtin index). Reads
   each module's raw manifest rather than isaac.foundation.module.berths'
   introspection helpers, which aren't available at every foundation pin a
   module may carry (isaac-lp5y)."
  [index]
  (->> (vals index)
       (mapcat (fn [entry] (keys (get-in entry [:manifest :isaac/cli]))))
       (map name)
       set))

(describe "isaac.cron handbook chapter (isaac-lp5y)"

  (around [example] (nexus/-with-nexus {:fs (fs/real-fs)} (example)))

  (it "explains required tools and the failed-run state"
    (let [chapter (chapter-text)]
      (should-contain "requires: [\"lens/*\"]" chapter)
      (should-contain "required tools unavailable:" chapter)
      (should-contain ":last-status :failed" chapter)))

  (it "discovers agent model validation through its pinned manifest"
    (let [manifest (get-in (discovery/builtin-index) [:isaac.agent :manifest])]
      (should-not-be-nil (get-in manifest [:isaac.config/validation-ref :model-exists?]))
      (should= (edn/read-string
                 (slurp (io/resource "isaac-manifest.edn")))
               (get-in (discovery/builtin-index) [:isaac.cron :manifest]))))

  (it "ships at the manifest's declared classpath resource"
    (should-not-be-nil (chapter-text)))

  (it "every `config:<path>` reference resolves against the composed config schema"
    (let [text        (chapter-text)
          root-schema (schema-compose/effective-root-schema (discovery/builtin-index))
          unresolved  (remove #(schema-resolve/schema-for-data-path root-schema %)
                              (config-refs text))]
      (should= [] unresolved)))

  (it "every `isaac <command>` invocation names a registered top-level CLI command"
    (let [text    (chapter-text)
          known   (known-cli-commands (discovery/builtin-index))
          unknown (remove known (cli-commands-mentioned text))]
      (should= [] unknown))))
