Feature: A cron run held behind a busy session is settled when its turn ends (isaac-jyih)
  A job that fires on a busy session is queued behind the running turn. That
  is a deferral, not an empty reply: the job is recorded as deferred with the
  id of the held turn, and it settles when that turn ends. If the server
  restarted in between, or the turn parked on provider weather, the reply
  waits on the turn record (isaac-27hr) and the job's next tick delivers it
  once, clears it, and then fires as usual.

  While the held turn is still queued, running or parked, ticks are skipped.
  There is no time limit on a parked turn: a clock can't tell that a turn is
  over, and a second one would talk over the first.

  Background:
    Given default Grover setup
    And config:
      | tz                        | America/Chicago                |
      | cron.watch-report.when    | FREQ=DAILY;BYHOUR=6;BYMINUTE=0 |
      | cron.watch-report.crew    | main                           |
      | cron.watch-report.prompt  | File the watch report.         |
      | cron.watch-report.session | harbor                         |
      | cron.watch-report.create  | never                          |
      | cron.watch-report.comm    | longwave                       |
      | cron.watch-report.to      | captain                        |
    And the following sessions exist:
      | name   | crew |
      | harbor | main |

  @wip
  Scenario: a tick on a busy session is recorded as deferred, not failed
    Given session "harbor" is in flight
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the isaac file "cron.edn" EDN contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-21T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.last-error  | nil                      |
      | watch-report.held-id     | #*                       |
    And the log has entries matching:
      | level | event              | job          | reason           | held-id |
      | :info | :cron/job-deferred | watch-report | :waiting-session | #*      |
    And the log has no entries matching:
      | event            |
      | :cron/job-failed |

  @wip
  Scenario: the held turn's reply is delivered when the turn ends
    Given config:
      | key                          | value  |
      | defaults.crew.mid-turn-input | :queue |
    And the following model responses are queued:
      | type | content           | model | wait |
      | text | Setting sail.     | echo  | true |
      | text | Dawn watch clear. | echo  |      |
    When the user sends "Leave harbor" on session "harbor" without waiting via memory comm
    Then within 5 seconds session "harbor" is waiting on the model
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    And the turns on session "harbor" finish
    Then the isaac file "cron.edn" EDN contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-21T06:00:00-0500 |
      | watch-report.last-status | succeeded                |
      | watch-report.last-error  | nil                      |
    And the isaac file "cron.edn" does not contain "held-id"
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value             |
      | target  | captain           |
      | content | Dawn watch clear. |
    And the log has entries matching:
      | level | event               | job          | held-id |
      | :info | :cron/job-succeeded | watch-report | #*      |

  @wip
  Scenario: a held turn that fails settles its job as failed
    Given config:
      | key                          | value  |
      | defaults.crew.mid-turn-input | :queue |
    And the following model responses are queued:
      | type  | content          | model | wait |
      | text  | Setting sail.    | echo  | true |
      | error | lamp oil spilled | echo  |      |
    When the user sends "Leave harbor" on session "harbor" without waiting via memory comm
    Then within 5 seconds session "harbor" is waiting on the model
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    And the turns on session "harbor" finish
    Then the isaac file "cron.edn" EDN contains:
      | path                     | value                  |
      | watch-report.last-status | failed                 |
      | watch-report.last-error  | #".*lamp oil spilled.*" |
    And the isaac file "cron.edn" does not contain "held-id"
    And the directory "comm/delivery/pending" has exactly 0 files

  @wip
  Scenario: the next tick delivers a finished held turn's stored reply, then fires
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :finished              |
      | outcome | :ok                    |
      | reply   | Dawn watch clear.      |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    And the following model responses are queued:
      | type | content              | model |
      | text | Next watch clear.    | echo  |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the directory "comm/delivery/pending" has exactly 2 files
    And the log has entries matching:
      | level | event               | job          | held-id |
      | :info | :cron/held-settled  | watch-report | dawn-1  |
      | :info | :cron/job-succeeded | watch-report | dawn-1  |
      | :info | :cron/job-fired     | watch-report |         |
      | :info | :cron/job-succeeded | watch-report |         |
    And the isaac file "cron.edn" EDN contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-21T06:00:00-0500 |
      | watch-report.last-status | succeeded                |
    And the isaac file "cron.edn" does not contain "held-id"

  @wip
  Scenario: a delivered reply leaves the turn record and is never delivered again
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :finished              |
      | outcome | :ok                    |
      | reply   | Dawn watch clear.      |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    And the following model responses are queued:
      | type | content                | model |
      | text | Next watch clear.      | echo  |
      | text | Third watch clear.     | echo  |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    And the scheduler ticks at "2026-04-22T06:00:00-0500"
    Then the directory "comm/delivery/pending" has exactly 3 files
    And the log has exactly 1 entries matching:
      | event              | held-id |
      | :cron/held-settled | dawn-1  |
    And the isaac file "turns/dawn-1.edn" does not contain "Dawn watch clear."
    And the isaac file "turns/dawn-1.edn" EDN contains:
      | path          | value      |
      | reply-cleared | :delivered |
      | reply-chars   | 17         |

  @wip
  Scenario: a held turn that ended in error settles as failed with its reason
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :finished              |
      | outcome | :error                 |
      | reason  | lamp oil spilled       |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    And the following model responses are queued:
      | type | content              | model |
      | text | Next watch clear.    | echo  |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the log has entries matching:
      | level | event            | job          | held-id | outcome | message          |
      | :warn | :cron/job-failed | watch-report | dawn-1  | :error  | lamp oil spilled |
    And the only file in "comm/delivery/pending" EDN contains:
      | path    | value                |
      | content | Next watch clear.    |

  @wip
  Scenario: the stored reply is found through the turn that resumed the held one
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path       | value                  |
      | id         | dawn-1                 |
      | session    | harbor                 |
      | input      | File the watch report. |
      | state      | :finished              |
      | outcome    | :interrupted           |
      | resumed-by | dawn-2                 |
    And the isaac EDN file "turns/dawn-2.edn" exists with:
      | path    | value             |
      | id      | dawn-2            |
      | session | harbor            |
      | input   | Carry on.         |
      | state   | :finished         |
      | outcome | :ok               |
      | resumes | dawn-1            |
      | reply   | Dawn watch clear. |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    And the following model responses are queued:
      | type | content              | model |
      | text | Next watch clear.    | echo  |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the directory "comm/delivery/pending" has exactly 2 files
    And the isaac file "turns/dawn-2.edn" EDN contains:
      | path          | value      |
      | reply-cleared | :delivered |

  @wip
  Scenario: a tick is skipped while the held turn is still queued
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :waiting-session       |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the log has entries matching:
      | level | event             | job          | held-id | scheduled-at             |
      | :info | :cron/job-skipped | watch-report | dawn-1  | 2026-04-21T06:00:00-0500 |
    And the log has no entries matching:
      | event           |
      | :cron/job-fired |
    And the isaac file "cron.edn" EDN contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |

  @wip
  Scenario: a tick is skipped while the held turn is running
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :running               |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    When the scheduler ticks at "2026-04-21T06:00:00-0500"
    Then the log has entries matching:
      | level | event             | job          | held-id | scheduled-at             |
      | :info | :cron/job-skipped | watch-report | dawn-1  | 2026-04-21T06:00:00-0500 |
    And the log has no entries matching:
      | event           |
      | :cron/job-fired |
    And the isaac file "cron.edn" EDN contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |

  @wip
  Scenario: a held turn parked on weather keeps its job waiting, however long the outage
    Given the isaac EDN file "turns/dawn-1.edn" exists with:
      | path    | value                  |
      | id      | dawn-1                 |
      | session | harbor                 |
      | input   | File the watch report. |
      | state   | :suspended             |
      | outcome | :ok                    |
    And the isaac EDN file "cron.edn" contains:
      | path                     | value                    |
      | watch-report.last-run    | 2026-04-20T06:00:00-0500 |
      | watch-report.last-status | deferred                 |
      | watch-report.held-id     | dawn-1                   |
    When the scheduler ticks at "2026-04-23T06:00:00-0500"
    Then the log has entries matching:
      | level | event             | job          | held-id |
      | :info | :cron/job-skipped | watch-report | dawn-1  |
    And the log has no entries matching:
      | event            |
      | :cron/job-failed |
    And the isaac file "cron.edn" EDN contains:
      | path                     | value    |
      | watch-report.last-status | deferred |
      | watch-report.held-id     | dawn-1   |
