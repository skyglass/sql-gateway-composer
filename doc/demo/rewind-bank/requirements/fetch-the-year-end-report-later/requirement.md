# Fetch the Year-End Report Later

`req~rewind-bank.fetch-the-year-end-report-later~1`

Ben, Rewind Bank's analyst, must be able to submit the year-end balance report as a long read, close his SQL tool, and
fetch the result an hour later through another gateway instance, while "statement-worker", which logs in with its own
role, cannot fetch Ben's result.

The gateway's own scenarios prove it today with the analyst and the schema `transfers`
(`run-long-reads-asynchronously`): a submission answered at once
(`scn~statement-intake.long-read-runner-answers-a-submission-with-a-query-id-at-once~1`), its status on a new
connection (`scn~statement-intake.long-read-runner-reports-a-completed-read-with-its-row-count~1`), a fetch through
another instance (`scn~statement-intake.long-read-runner-fetches-through-another-instance~1`), and the refusal of
another login (`scn~statement-intake.long-read-runner-refuses-another-login-the-result~1`). These scenarios run once
the demo application has Ben's report.

Status: proposed

Covers:
- `feat~rewind-bank~1`

Needs: scn
