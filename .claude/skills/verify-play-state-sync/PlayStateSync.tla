---------------------------- MODULE PlayStateSync ----------------------------
(***************************************************************************)
(* finimal's play-state sync for ONE item, several accounts on one server. *)
(* Every action is one indivisible step of the real code; the comment on  *)
(* each condition names the file and line (Coverage in SKILL.md).          *)
(*                                                                         *)
(* A play state is the local change it carries (t: when now() was read, on *)
(* the server's clock; 0 is never played), the LastPlayedDate the server   *)
(* keeps for it (d), and the account it was recorded for (by). Each change *)
(* reads a new now(), so a newer t is a newer state, and locally d = t.    *)
(* The server dates a progress or stop report on arrival (Server.kt:448),  *)
(* so a report it stores keeps its t but gets a later d. An idle stop      *)
(* rewrites the pending entry with the same t and d; idle marks that copy. *)
(***************************************************************************)
EXTENDS Naturals

CONSTANTS Accounts,          \* accounts saved on the device, all on one server
          MaxClock,          \* bound on now() reads and report arrivals
          Reports,           \* FALSE: no player reports in this run
          Edits,             \* FALSE: no startOver or setPlayed in this run
          Plays,             \* FALSE: no unsynced item is opened in the player in this run
          Starts,            \* FALSE: no player reports its start in this run
          \* TRUE is the code as it is. FALSE puts back the bug a fix removed (run.sh, replay rows).
          StampOnDisk,       \* a change reads now() inside the App.disk task that records it
          RedateNewer,       \* a change recorded while a report was out is dated again when it returns
          RedateAtStart,     \* a change still pending when the player reports its start is dated again
          UsesOwner,         \* 7639821: reports, flush and confirms use the Owner recorded with the state
          ReportRecheck,     \* 7639821: a report is sent only while its state is still pending
          FlushRecheck,      \* 7639821: a flush pushes only while its snapshot is still pending
          PlayLock,          \* opening an unsynced item compares it with the server under the item's lock
          FlushLock          \* 7639821 (`reports`), 7cbbb32 (itemLock): the flush pushes under the item's lock

None == [t |-> 0, d |-> 0, by |-> "none", idle |-> FALSE]   \* PendingStore has no entry
Local(t, u) == [t |-> t, d |-> t, by |-> u, idle |-> FALSE]

VARIABLES
    clock,    \* Server.now(): server clock, Server.kt:130
    cur,      \* the logged-in account: prefs.userId and the api token
    pending,  \* pending[u]: account u's PendingStore entry (App.pending, Platform.kt:144)
    latest,   \* ghost: newest t recorded for account u
    server,   \* server[u]: the server's UserData for account u
    ed,       \* the one startOver or setPlayed between its now() and its record
    rep,      \* the one report (reportProgress / reportStop), with its Owner u once recorded
    fl,       \* the one flush (the flushing Mutex, Server.kt:757), with its Owner u
    pl        \* the one opening of an unsynced item in the player (newestUserData), with its Owner u

vars == <<clock, cur, pending, latest, server, ed, rep, fl, pl>>

EdIdle == [pc |-> "idle", t |-> 0]
RepIdle == [pc |-> "idle", st |-> None, u |-> "none", ok |-> FALSE]
FlIdle == [pc |-> "idle", snap |-> None, view |-> None, u |-> "none"]
PlIdle == [pc |-> "idle", snap |-> None, view |-> None, u |-> "none"]

Init ==
    /\ clock = 0
    /\ cur \in Accounts
    /\ pending = [u \in Accounts |-> None]
    /\ latest = [u \in Accounts |-> 0]
    /\ server = [u \in Accounts |-> [t |-> 0, d |-> 0, by |-> u, idle |-> FALSE]]
    /\ ed = EdIdle
    /\ rep = RepIdle
    /\ fl = FlIdle
    /\ pl = PlIdle

\* Without an Owner, each step uses the account logged in when it runs: `api`, `userId`, App.pending.
RepAcct == IF UsesOwner THEN rep.u ELSE cur
FlAcct == IF UsesOwner THEN fl.u ELSE cur

\* itemLock(id) (Server.kt:133): a report holds it from its check until it is dated again, a flush
\* from its check until its push returns.
ReportHoldsLock == rep.pc \in {"send", "confirm", "redate", "start", "started"}
FlushHoldsLock == FlushLock /\ fl.pc = "send"
PlayHoldsLock == PlayLock /\ pl.pc \in {"fetch", "pick"}

\* recordOnDisk (Server.kt:523), one App.disk task: owner() and a put into its pending file
\* (Server.kt:524-527), whichever change it holds.
Record(st) ==
    /\ pending' = [pending EXCEPT ![cur] = st]
    /\ latest' = [latest EXCEPT ![cur] = IF st.t > @ THEN st.t ELSE @]

\* PendingStore.confirm and confirmAll (PendingStore.kt:61, :80): remove the entry only if it is still that state.
Confirm(p, u, st) == IF p[u] = st THEN [p EXCEPT ![u] = None] ELSE p

\* shouldPush (PlayState.kt:51): newer LastPlayedDate wins; a server state without a date never wins.
ShouldPush(local, view) == view.d = 0 \/ local.d >= view.d   \* PlayState.kt:52, :54

-----------------------------------------------------------------------------
\* startOver (Server.kt:582) and setPlayed (Server.kt:597) read now() inside the App.disk task
\* that records the change (record, recordAll: Server.kt:544, :557). No report follows.
\* Without StampOnDisk, now() is read on the caller's thread before the hop (EditStamp, then EditRecord).
EditStamp ==
    /\ Edits
    /\ ed.pc = "idle"
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ IF StampOnDisk
       THEN /\ Record(Local(clock + 1, cur))
            /\ UNCHANGED ed
       ELSE /\ ed' = [pc |-> "stamped", t |-> clock + 1]
            /\ UNCHANGED <<pending, latest>>
    /\ UNCHANGED <<cur, server, rep, fl, pl>>

EditRecord ==
    /\ ed.pc = "stamped"
    /\ Record(Local(ed.t, cur))
    /\ ed' = EdIdle
    /\ UNCHANGED <<clock, cur, server, rep, fl, pl>>

\* reportProgress (Server.kt:432) and reportStop (Server.kt:490-491) read now() inside the App.disk
\* task that records the report's state, and keep the Owner. Without StampOnDisk, reportProgress read
\* now() on Dispatchers.IO first (ReportStamp, then ReportRecord).
ReportStamp ==
    /\ Reports
    /\ rep.pc = "idle"
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ IF StampOnDisk
       THEN /\ Record(Local(clock + 1, cur))
            /\ rep' = [pc |-> "wait", st |-> Local(clock + 1, cur), u |-> cur, ok |-> FALSE]
       ELSE /\ rep' = [pc |-> "stamped", st |-> Local(clock + 1, "none"), u |-> "none", ok |-> FALSE]
            /\ UNCHANGED <<pending, latest>>
    /\ UNCHANGED <<cur, server, ed, fl, pl>>

ReportRecord ==
    /\ rep.pc = "stamped"
    /\ Record(Local(rep.st.t, cur))
    /\ rep' = [pc |-> "wait", st |-> Local(rep.st.t, cur), u |-> cur, ok |-> FALSE]
    /\ UNCHANGED <<clock, cur, server, ed, fl, pl>>

\* report() takes itemLock and, unless a newer local change replaced the entry, starts the request
\* with the Owner's client (Server.kt:452-454). Nothing holds a record back until the server answers.
ReportCheck ==
    /\ rep.pc = "wait"
    /\ ~FlushHoldsLock /\ ~PlayHoldsLock
    /\ rep' = IF ~ReportRecheck \/ pending[RepAcct] = rep.st   \* Server.kt:453
              THEN [rep EXCEPT !.pc = "send"]
              ELSE RepIdle
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, fl, pl>>

\* The server stores the reported position dated on arrival, or the request fails and runCatching
\* swallows it, leaving the entry for a flush (Server.kt:454). A failed request that the server
\* stored anyway is left out.
ReportSend ==
    /\ rep.pc = "send"
    /\ \/ /\ clock < MaxClock
          /\ clock' = clock + 1
          /\ server' = [server EXCEPT ![RepAcct] = [rep.st EXCEPT !.d = clock + 1]]
          /\ rep' = [rep EXCEPT !.pc = "confirm", !.ok = TRUE]
       \/ /\ rep' = [rep EXCEPT !.pc = "confirm", !.ok = FALSE]
          /\ UNCHANGED <<clock, server>>
    /\ UNCHANGED <<cur, pending, latest, ed, fl, pl>>

\* .onSuccess { confirm(owner, id, state) } (Server.kt:454, :589).
ReportConfirm ==
    /\ rep.pc = "confirm"
    /\ pending' = IF rep.ok THEN Confirm(pending, RepAcct, rep.st) ELSE pending
    /\ rep' = IF RedateNewer THEN [rep EXCEPT !.pc = "redate"] ELSE RepIdle
    /\ UNCHANGED <<clock, cur, latest, server, ed, fl, pl>>

\* An App.disk task, still under itemLock (Server.kt:455, :460-467): a change recorded since the check gets the
\* date now() + CLOCK_NOISE_MS, later than any arrival date so far. Then itemLock is released.
ReportRedate ==
    /\ rep.pc = "redate"
    /\ LET p == pending[RepAcct] IN
       pending' = IF p # None /\ p # rep.st
                  THEN [pending EXCEPT ![RepAcct] = [p EXCEPT !.d = clock + 1]]
                  ELSE pending
    /\ rep' = RepIdle
    /\ UNCHANGED <<clock, cur, latest, server, ed, fl, pl>>

\* reportStart (Server.kt:414): the player tells the server that it plays. It records nothing, and is sent
\* whether or not a change is pending. It takes the Owner (Server.kt:415), then waits for itemLock.
StartOwner ==
    /\ Starts
    /\ rep.pc = "idle"
    /\ rep' = [pc |-> "startwait", st |-> None, u |-> cur, ok |-> FALSE]
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, fl, pl>>

StartSend ==
    /\ rep.pc = "startwait"
    /\ ~FlushHoldsLock /\ ~PlayHoldsLock                  \* Server.kt:416
    /\ rep' = [rep EXCEPT !.pc = "start"]
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, fl, pl>>

\* The server dates the item on arrival and keeps its position, or the request fails and nothing follows.
StartArrive ==
    /\ rep.pc = "start"
    /\ \/ /\ clock < MaxClock
          /\ clock' = clock + 1
          /\ server' = [server EXCEPT ![RepAcct].d = clock + 1]
          /\ rep' = [rep EXCEPT !.pc = "started"]
       \/ /\ rep' = RepIdle
          /\ UNCHANGED <<clock, server>>
    /\ UNCHANGED <<cur, pending, latest, ed, fl, pl>>

\* An App.disk task, still under itemLock (Server.kt:426, :460-467): the pending change gets a date later than the arrival.
StartRedate ==
    /\ rep.pc = "started"
    /\ pending' = IF RedateAtStart /\ pending[RepAcct] # None
                  THEN [pending EXCEPT ![RepAcct].d = clock + 1]
                  ELSE pending
    /\ rep' = RepIdle
    /\ UNCHANGED <<clock, cur, latest, server, ed, fl, pl>>

\* reportStop with idle (Server.kt:483-487): the player sat paused since its last report. One App.disk
\* task rewrites owner()'s pending entry with the stop's rules applied and the entry's own date
\* (idleStop, PlayState.kt:62-65), and records nothing when no entry is pending. Its request is a
\* failed stop under itemLock (Server.kt:499-502), which leaves the server's play state alone, confirms
\* nothing and dates nothing again, so it has no further step here.
IdleStop ==
    /\ Reports
    /\ pending[cur] # None                                \* PlayState.kt:63
    /\ ~pending[cur].idle                                 \* a second idle stop writes the same copy
    /\ pending' = [pending EXCEPT ![cur].idle = TRUE]
    /\ UNCHANGED <<clock, cur, latest, server, ed, rep, fl, pl>>

-----------------------------------------------------------------------------
\* runFlush under `flushing`: owner() and its pending file, read on App.disk (Server.kt:669-676).
\* The hasPendingWork fast path and the recordVersion coalescing (Server.kt:630-654) only decide
\* whether a caller starts one; a flush may start whenever an entry is pending. A flush that waited while
\* the one before it found the server unreachable ends after its snapshot (Server.kt:680). It has changed
\* nothing by then, so it is a flush that never started.
FlushSnapshot ==
    /\ fl.pc = "idle"
    /\ pending[cur] # None                                \* Server.kt:670, :676
    /\ fl' = [pc |-> "fetch", snap |-> pending[cur], view |-> None, u |-> cur]
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, rep, pl>>

\* One list request for server state, as the Owner; a failure ends the flush (Server.kt:690-695).
FlushFetch ==
    /\ fl.pc = "fetch"
    /\ \/ fl' = [fl EXCEPT !.pc = "check", !.view = server[FlAcct]]
       \/ fl' = FlIdle
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, rep, pl>>

\* A Semaphore(4) permit, then itemLock, then the still-pending check and shouldPush against the
\* fetched view (Server.kt:706-711). Either way the item counts as confirmed unless the push fails
\* (Server.kt:724-725).
FlushCheck ==
    /\ fl.pc = "check"
    /\ FlushLock => ~ReportHoldsLock /\ ~PlayHoldsLock                      \* Server.kt:709
    /\ fl' = IF (~FlushRecheck \/ pending[FlAcct] = fl.snap) /\ ShouldPush(fl.snap, fl.view)   \* Server.kt:711
             THEN [fl EXCEPT !.pc = "send"]
             ELSE [fl EXCEPT !.pc = "confirm"]
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, rep, pl>>

\* POST /UserItems/{id}/UserData as the Owner, with the local LastPlayedDate (Server.kt:712-721).
\* A failure keeps the entry (Server.kt:735-741); 404 and 401 are not modeled.
FlushSend ==
    /\ fl.pc = "send"
    /\ \/ /\ server' = [server EXCEPT ![FlAcct] = fl.snap]
          /\ fl' = [fl EXCEPT !.pc = "confirm"]
       \/ /\ fl' = FlIdle
          /\ UNCHANGED server
    /\ UNCHANGED <<clock, cur, pending, latest, ed, rep, pl>>

\* owner.pending.confirmAll(confirmed) once every item is done, outside itemLock (Server.kt:748-752).
FlushConfirm ==
    /\ fl.pc = "confirm"
    /\ pending' = Confirm(pending, FlAcct, fl.snap)
    /\ fl' = FlIdle
    /\ UNCHANGED <<clock, cur, latest, server, ed, rep, pl>>

-----------------------------------------------------------------------------
\* The player opens an item with an unsynced state (newestUserData, Server.kt:295). Under itemLock it reads
\* owner() and, on App.disk, that account's entry (Server.kt:298-299).
PlayRead ==
    /\ Plays
    /\ pl.pc = "idle"
    /\ PlayLock => ~ReportHoldsLock /\ ~FlushHoldsLock    \* Server.kt:297
    /\ pending[cur] # None                                \* Server.kt:300
    /\ pl' = [pc |-> "fetch", snap |-> pending[cur], view |-> None, u |-> cur]
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, rep, fl>>

\* One list request for the item, as the Owner (Server.kt:301). A failure shows an error and changes nothing.
PlayFetch ==
    /\ pl.pc = "fetch"
    /\ \/ pl' = [pl EXCEPT !.pc = "pick", !.view = server[pl.u]]
       \/ pl' = PlIdle
    /\ UNCHANGED <<clock, cur, pending, latest, server, ed, rep, fl>>

\* The player starts from the newer of the two. A local state that lost is dropped, if it is still pending
\* (Server.kt:302-307). It posts nothing: the flush still pushes a local state that won.
PlayPick ==
    /\ pl.pc = "pick"
    /\ pending' = IF ShouldPush(pl.snap, pl.view) THEN pending ELSE Confirm(pending, pl.u, pl.snap)
    /\ pl' = PlIdle
    /\ UNCHANGED <<clock, cur, latest, server, ed, rep, fl>>

-----------------------------------------------------------------------------
\* Another device of account u plays the item; the server dates it on arrival.
OtherDevice(u) ==
    /\ clock < MaxClock
    /\ clock' = clock + 1
    /\ server' = [server EXCEPT ![u] = Local(clock + 1, u)]
    /\ UNCHANGED <<cur, pending, latest, ed, rep, fl, pl>>

\* switchTo (Server.kt:184): prefs change under synchronized(App) (Server.kt:187), the lock owner() reads under.
Switch ==
    /\ cur' \in Accounts \ {cur}
    /\ UNCHANGED <<clock, pending, latest, server, ed, rep, fl, pl>>

Next ==
    \/ EditStamp \/ EditRecord
    \/ ReportStamp \/ ReportRecord \/ ReportCheck \/ ReportSend \/ ReportConfirm \/ ReportRedate
    \/ StartOwner \/ StartSend \/ StartArrive \/ StartRedate
    \/ IdleStop
    \/ FlushSnapshot \/ FlushFetch \/ FlushCheck \/ FlushSend \/ FlushConfirm
    \/ PlayRead \/ PlayFetch \/ PlayPick
    \/ \E u \in Accounts : OtherDevice(u)
    \/ Switch

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
TypeOK ==
    /\ clock \in 0..MaxClock
    /\ cur \in Accounts
    /\ ed.pc \in {"idle", "stamped"}
    /\ rep.pc \in {"idle", "stamped", "wait", "send", "confirm", "redate", "startwait", "start", "started"}
    /\ fl.pc \in {"idle", "fetch", "check", "send", "confirm"}
    /\ pl.pc \in {"idle", "fetch", "pick"}

\* Progress is never lost: once an account has no unsynced entry, the server holds a state at
\* least as new as the newest one recorded for that account.
NoLostProgress ==
    \A u \in Accounts : pending[u] = None => server[u].t >= latest[u]

\* The player never starts from a state older than the one recorded on this device.
PlayStartsFromNewest ==
    pl.pc = "pick" => ShouldPush(pl.snap, pl.view) \/ pl.view.t >= pl.snap.t

\* Progress never reaches another account (design.md Sync rule 9).
OwnAccountOnly ==
    \A u \in Accounts : server[u].by = u
=============================================================================
