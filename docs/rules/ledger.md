## Rules

- Money cannot be created or destroyed, it only moves. Money in and money out per entry must total to 0, if it doesn’t then it is rejected.
- (A)CID. Follows the all or nothing principle, If for example money moves out without moving in from a crash or bug then those entries are simply rejected. The whole entry is saved or none of it.
- AC(I)D. Follows the isolation principle where only two payments mush never spend the same money.
- The ledger records this from both sides of the transaction
- The ledger never changes or removes records, only adds
- Any errors or mistakes are fixed by adding a ‘reverse entry’
- After settlement, all temporary accounts must be back at zero and both banks' records of the same debt must match. Any mismatch is reported, never corrected automatically
- Posting amounts cannot be zero.
- The simulation will be in AUD.
- An entry should reject when an account does not exist.
- An customer accounts cannot have negative balances. The bank's own internal accounts can. 
- Each bank has it own books. The simulator stores them in shared tables, with every account belonging to exactly one bank. One payment creates two separate entries in two separate ledgers. An issuers bank does not write in the acquirers' ledger.
- The ledger must show what caused the transaction
- Duplicate entries are refused with the same cause
- The ledger stores every transaction that was made since the account opened so balances can be calculated from those entries. 

