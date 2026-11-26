# Examples

Each example is one package under `src/main/kotlin` with a test of the same name under `src/test/kotlin`. Read the test first. It states what the example does and proves it.

Every example has the same shape. An application service reads what it needs, hands it to pure domain code that decides, and writes the decision. Only the application service and the adapters use `Effect`.

| Package | Subject | What it shows | Read first |
| --- | --- | --- | --- |
| `shop` | A checkout over Spring MVC and Exposed | Ports with an implementation behind each, retries, timeouts, scoped reservations, transactions | `shop/CheckoutTest.kt` |
| `shipping` | Planning a shipment for an order | State as one type per phase, steps as pure functions over a slice of that state, phases that run their steps together | `shipping/ShipmentPlanTest.kt` |
| `accounthealth` | Scoring a customer account | The same style. The core returns its decision as data and the application service carries it out | `accounthealth/AccountHealthTest.kt` |
| `cards` | Authorising a company card purchase | An aggregate that decides with a method, and a retry when another purchase saved first | `cards/CardAuthorisationTest.kt` |
| `cashposition` | Adding up balances across banks | `Effect.partition` over bank feeds, so one expired link does not stop the others | `cashposition/CashPositionTest.kt` |
| `banksync` | Syncing bank transactions | Cursors, a retry for a feed that fails once, and one ledger change that carries entries and cursors together | `banksync/TransactionSyncTest.kt` |
| `ledger` | A double-entry ledger | Transactions as movements between accounts, accounts that hold several currencies, exchange, reversal, and conservation under concurrent posting | `ledger/LedgerTest.kt` |
| `customerimport` | Importing customers from a provider | Validation at the boundary, deduplication and merging, a real HTTP client, Exposed, and one transaction for the customers and the cursor | `customerimport/CustomerImportTest.kt` |

The stores in `cards`, `cashposition`, `banksync` and `ledger` are in-memory fakes that live with the tests. `shop` and `customerimport` run against H2.

Run them with `./gradlew :examples:test`.
