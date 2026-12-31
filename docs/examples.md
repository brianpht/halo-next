# halo-next Examples

Runnable usage examples that exercise the public API end to end. Example code
lives in the `src/examples` source set and is cold-path demo code: it is excluded
from the `-Werror` and checkstyle hot-path gates (same treatment as the `jmh` and
`benchmark` source sets) and may allocate freely.

## Finance: durable account ledger

`io.justrade.halonext.examples.finance` implements a small double-entry ledger -
the balance store of a payments or trading back office. Each account is a key and
its serialized `AccountState` (balance in integer minor units, a monotonic
version, and a last-updated timestamp) is the value.

The example leans on the engine guarantees that matter most for money:

- Durability / crash recovery - a flushed transfer survives a restart; reopening
  replays the index so no balance is ever lost.
- Read amplification = 1 - a balance lookup is a single disk read.
- Append-only history - every mutation is a new record, a natural fit for an
  auditable ledger; compaction reclaims superseded versions.

### What it proves

Balances are held in integer minor units (cents), never floating point, so no
rounding error creeps in. `transfer` debits one account and credits another by
the same amount, so the sum of all balances is invariant. The driver asserts that
invariant after every phase:

```mermaid
flowchart LR
    A[open N accounts] --> B[M random transfers]
    B --> C[drain + close a batch]
    C --> D[compaction]
    D --> E[close + reopen]
    E --> F{total conserved\nand balances match?}
    F -->|yes| G[PASS]
    F -->|no| H[FAIL exit 1]
```

The key step is 5: the store is closed and reopened, then the full reconciliation
total and every individual balance are checked against an in-memory oracle. If the
engine lost or corrupted a single transfer the total would not reconcile and the
example exits non-zero.

### Run it

```
./gradlew ledgerExample
./gradlew ledgerExample -Paccounts=5000 -Ptransfers=50000 -Pdir=/tmp/halo-ledger
```

Properties: `-Paccounts` (default 2000), `-Ptransfers` (default 20000), `-Pdir`
(default `<java.io.tmpdir>/halo-ledger`).

Sample output:

```
== halo-next finance usecase: durable account ledger ==
dir=/tmp/halo-ledger accounts=2000 transfers=20000 opening=1000.00
[1] opened 2000 accounts, total=2000000.00
[2] applied 19961 transfers (0 rejected)
[3] drained and closed 100 accounts, live=1900
[4] compaction complete=true
[5] closed store. reopening to prove balances survive restart...
[6] reconciliation: total=2000000.00 expected=2000000.00 liveAccounts=1900
RESULT: PASS - ledger balances are conserved and durable across restart.
```

### Files

- `AccountState.java` - immutable account snapshot plus the fixed 24-byte value
  codec.
- `LedgerStore.java` - domain wrapper over `HaloDB`: `openAccount`, `transfer`,
  `balanceOf`, `closeAccount`, and a `totalBalanceMinor` reconciliation scan.
- `LedgerExample.java` - the runnable scenario and invariant checks.
