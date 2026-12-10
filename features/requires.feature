Feature: Cron jobs can require tools
  A job may name the tools it cannot do its work without, under
  :requires, with the same tokens a crew's tools.allow takes: an exact
  tool (:fs/read) or a whole namespace (:lens/*). When the job fires,
  every token must match at least one tool the job's crew would be
  offered on that turn. If one does not, the turn is not run: a report
  written without its data source is worse than no report, and the run
  is recorded as failed with the missing tokens named, so the failure
  is visible in <root>/cron.edn and the log.

  Background:
    Given default Grover setup

  @wip
  Scenario: a job whose required tools are missing does not run and records failed
    Given config:
      | tz                           | America/Chicago                |
      | sessions.naming-strategy     | sequential                     |
      | crew.main.tools.allow        | [:fs/read :lens/*]             |
      | cron.morning-report.when     | FREQ=DAILY;BYHOUR=9;BYMINUTE=0 |
      | cron.morning-report.crew     | main                           |
      | cron.morning-report.prompt   | Post the morning report.       |
      | cron.morning-report.requires | [:fs/read :lens/*]             |
    And the following model responses are queued:
      | type | content         | model |
      | text | Report posted.  | echo  |
    When the scheduler ticks at "2026-04-21T09:00:00-0500"
    Then session "session-1" does not exist
    And the isaac file "cron.edn" EDN contains:
      | path                       | value                              |
      | morning-report.last-run    | 2026-04-21T09:00:00-0500           |
      | morning-report.last-status | failed                             |
      | morning-report.last-error  | #"required tools unavailable: lens/\*" |
    And the log has entries matching:
      | level | event            | job            | outcome        |
      | :warn | :cron/job-failed | morning-report | :missing-tools |

  @wip
  Scenario: a job whose required tools are all offered runs as usual
    Given config:
      | tz                           | America/Chicago                |
      | sessions.naming-strategy     | sequential                     |
      | crew.main.tools.allow        | [:fs/read]                     |
      | cron.morning-report.when     | FREQ=DAILY;BYHOUR=9;BYMINUTE=0 |
      | cron.morning-report.crew     | main                           |
      | cron.morning-report.prompt   | Post the morning report.       |
      | cron.morning-report.requires | [:fs/read]                     |
    And the following model responses are queued:
      | type | content         | model |
      | text | Report posted.  | echo  |
    When the scheduler ticks at "2026-04-21T09:00:00-0500"
    Then session "session-1" has transcript matching:
      | type    | message.role | message.content          |
      | message | user         | Post the morning report. |
      | message | assistant    | Report posted.           |
    And the isaac file "cron.edn" EDN contains:
      | path                       | value     |
      | morning-report.last-status | succeeded |

  @wip
  Scenario: a tool the crew is not allowed does not satisfy a requirement
    Given config:
      | tz                           | America/Chicago                |
      | sessions.naming-strategy     | sequential                     |
      | crew.main.tools.allow        | [:fs/read]                     |
      | cron.morning-report.when     | FREQ=DAILY;BYHOUR=9;BYMINUTE=0 |
      | cron.morning-report.crew     | main                           |
      | cron.morning-report.prompt   | Post the morning report.       |
      | cron.morning-report.requires | [:fs/write]                    |
    When the scheduler ticks at "2026-04-21T09:00:00-0500"
    Then the isaac file "cron.edn" EDN contains:
      | path                       | value                                   |
      | morning-report.last-status | failed                                  |
      | morning-report.last-error  | #"required tools unavailable: fs/write" |
