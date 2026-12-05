# Structured diagnostics

**Share diagnostic logs** writes a ZIP with a human-readable `report.txt`
and rotating JSONL history in `events/`. The event history survives process
restarts in `noBackupFilesDir/diagnostic_events/`.

Use the report for the build version, source revision and device environment.
Use the timeline in `events/` to follow app lifecycle, crashes, Android network
events, IC-705 session recovery and PTT transitions. The structured logger
redacts fields such as passwords, passcodes, tokens and precise latitude and
longitude. Review the report and events before sharing.
