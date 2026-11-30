# Mini Loan Origination System

Java 17 + JDBC + MySQL application that takes a customer from loan application through eligibility check, review, credit approval and simulated disbursement, and finally pushes the case to a core banking table. It has a menu driven console and a small web interface, both using the same service layer.

Built for the Newgen Java & SQL campus assignment.

## Workflow

```
DRAFT -> UNDER_REVIEW -> CREDIT_APPROVAL -> APPROVED -> DISBURSED -> CORE_BANKING_PUSH -> EXIT
            |                  |
            +--> REJECTED <----+
```

| Stage | Who | What happens |
|---|---|---|
| DRAFT | Maker | Application is captured and can be edited. Submit runs the eligibility check. |
| UNDER_REVIEW | Reviewer | Eligible cases wait here. Approve sends to credit approval, reject needs a reason. |
| CREDIT_APPROVAL | Credit approver | Final sanction. Approval keeps requested amount and tenure and generates the Application Form. |
| APPROVED | Operations | Ready to disburse, exactly once, for the full sanctioned amount. |
| DISBURSED | System | Waiting for the core banking push utility. |
| CORE_BANKING_PUSH / EXIT | System | Utility writes the NG_CORE_BANKING row and moves the case to EXIT in one transaction. |
| REJECTED | - | Terminal. Rejection reasons and failed rules are kept. |

If eligibility fails on submission the case is recorded as `DRAFT -> UNDER_REVIEW` and then `UNDER_REVIEW -> REJECTED` by `SYSTEM`, with every failed rule stored.

## Requirements

- JDK 17 or newer
- MySQL 8.0.16+ (CHECK constraints and generated columns are used)
- Maven 3.8+

## Running

1. Create a MySQL user or use root. The database itself is created on first start (`createDatabaseIfNotExist=true`) and tables are created from `src/main/resources/sql/schema.sql`.
2. Set the connection in `config/application.properties`:

   ```properties
   db.url=jdbc:mysql://localhost:3306/loan_origination?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true
   db.user=root
   db.password=root
   ```

   You can also put overrides in `config/application-local.properties` (git ignored) or use the `LOS_DB_URL`, `LOS_DB_USER`, `LOS_DB_PASSWORD` environment variables.

3. Build and start:

   ```bash
   mvn clean package
   java -jar target/loan-origination.jar
   ```

   This starts the console menu, the background utilities and the web interface on http://localhost:8080.
   The web interface has a light and a dark theme (toggle in the top bar), a dashboard with portfolio charts,
   and an application view with the repayment schedule, FOIR gauge and full timeline.

   - `--no-web` console only
   - `--web-only` web interface and utilities, no console menu

Run from the project folder so that `config/` is found. Optional sample customers are in `db/sample-data.sql`.

## Configuration

`config/application.properties`

| Key | Default | Meaning |
|---|---|---|
| business.date | blank (today) | Business date used for age, review ageing and timestamps. Can also be changed at runtime from Settings. |
| review.utility.time | 09:00 | Time of day for the overdue review utility |
| review.utility.interval.hours | 24 | Repeat interval after the first run |
| review.overdue.days | 2 | Reviews older than this many calendar days are overdue |
| core.push.interval.seconds | 30 | How often the core banking push runs |
| export.dir | exports | Where `pending_reviews_yyyyMMdd.csv` files go |
| forms.dir | application-forms | Generated application forms |
| branches | 4 branches | `CODE:Name` pairs |

`config/product-rules.properties` holds the lending parameters (amount and tenure ranges, minimum income, interest rate, co-borrower flag, age limits, FOIR limit). Business can edit this file or use the Settings screen; it is re-read when it changes, no restart needed.

## Rules implemented

- Age 21 to 60 completed years on the business date, no future date of birth
- Mobile exactly 10 digits and unique (Java check plus unique key and CHECK constraint)
- PERSONAL: INR 50,000 to 5,00,000, 12 to 60 months, income at least 20,000, 12% p.a.
- EDUCATION: INR 1,00,000 to 10,00,000, 12 to 84 months, income at least 15,000, 10% p.a., no co-borrower
- Income positive, obligations not negative, tenure a whole number
- One active application (DRAFT, UNDER_REVIEW, CREDIT_APPROVAL, APPROVED) per customer per product, enforced in Java and by a unique index on a generated column
- EMI = P x r x (1+r)^n / ((1+r)^n - 1), rounded to 2 decimals
- FOIR = (obligations + rounded EMI) / income x 100, eligible when at most 50%. The comparison is done without rounding so 50.00004% fails.
- All amounts shown in Indian grouping, e.g. 12,34,567.00
- Submission, decisions and disbursement each run in one transaction together with the history row; any failure rolls back the whole thing
- One disbursement per application and a globally unique reference, both enforced by unique keys

## Reports

All six are in `src/main/resources/sql/reports.sql` as parameterised queries and can be run from the console (Reports menu) or the web Reports page.

1. Application register, filter by product and status
2. Product pipeline by product/status and by branch/product
3. Disbursements daily, monthly or quarterly for a date range, plus branch wise
4. Overdue reviews with days waiting
5. Customers with applications but no disbursement
6. Repeat applicants (GROUP BY ... HAVING)

## Background utilities

- **Review monitor** uses `ScheduledExecutorService` to run at the configured time every day. It finds UNDER_REVIEW cases, creates one `REVIEW_OVERDUE` alert per overdue case (unique key on application + alert type, so re-runs never duplicate) and exports all pending reviews to CSV with an `OverdueFlag` column. "Run utility now" in both UIs calls the same method. Each run is logged in `utility_run`.
- **Core banking push** runs every few seconds. For each DISBURSED case it moves the status, inserts into `NG_CORE_BANKING` and writes history in one transaction. A unique key on `application_id` and the conditional status update make sure nothing is pushed twice, and since every cycle picks up all DISBURSED rows, a failed push is simply retried next time.

## Project layout

```
src/main/java/com/newgen/los
  App.java, AppContext.java   entry point and wiring
  config/      application config, product rules, business clock
  model/       entities and enums
  dao/         JDBC access, one DAO per table, transaction helper
  service/     business logic: eligibility, workflow rules, decisions, disbursement, reports
  utility/     review monitor, core banking push, scheduler
  console/     menu driven console
  web/         JDK HttpServer + JSON API
  util/        money and date formatting, CSV writer, named SQL loader
src/main/resources
  sql/schema.sql, sql/reports.sql
  web/         index.html, app.css, app.js
docs/          design document, ER diagram, test cases, presentation
```

## Tests

```bash
mvn test
```

Unit tests cover EMI/FOIR, the worked example, FOIR at exactly 50%, product boundaries, ages 20/21/60/61, Indian number formatting, state transitions and the SQL loader.

`WorkflowIntegrationTest` runs the full workflow against MySQL. Point it at an empty scratch schema:

```bash
export LOS_TEST_DB_URL="jdbc:mysql://localhost:3306/los_test?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true"
export LOS_TEST_DB_USER=root
export LOS_TEST_DB_PASSWORD=root
mvn test
```

It covers duplicate mobile, duplicate active application, invalid transitions, missing rejection reason, duplicate and repeated disbursement, rollback on a forced failure, review ageing at 2 and 3 days, repeat utility runs without duplicate alerts, core banking push without duplicates, and data surviving a restart. Without the variable it is skipped.

## Demonstrating a rollback

Utilities -> Rollback test arms a failure in the next submission, decision or disbursement. The failure is thrown after the first insert/update inside the transaction, so you can check afterwards that the status, history and disbursement tables are unchanged.
