------------------------------- MODULE Scratch -------------------------------
\* A bare line number is Scratch.kt at the hashes in SKILL.md. Entries are numbered in the order
\* entry(key) creates them, so a higher number is a newer entry for the same key.
EXTENDS Integers, Sequences

CONSTANTS
    NChunks,               \* chunks in the file
    MaxEntries,            \* entries entry(key) may create in one run
    DeleteFindsEntry,      \* TRUE: delete(key) runs only while an entry is in the map
    IgnoresRange,          \* TRUE: the server answers every Range request with 200 from byte 0
    PreFixDeleteUnlocked,  \* 5beae1e replays, all FALSE for the code: deleteRecursively after the lock (:78-89)
    PreFixNoGoneCheck,     \* no gone check at the hand-off (:731), the rename (:591) and in finally (:535)
    PreFixNoDeadline,      \* the failed-open retry ignores the deadline (:380)
    PreFixNoSkip,          \* no skipping to the target in a 200 response (:689)
    PreFixDeleteNoRecheck, \* delete does not check that entries[key] is still the one it read (:80)
    PreFixOpenUnlocked,    \* the part is opened after leaving the lock (:683-687)
    ServerChanges,         \* TRUE: the file is replaced once by one of the same length, and any response may ignore Range
    PreFixNoVersionCheck,  \* a kept part is continued without comparing the file's version (:635)
    PreFixLengthNoGone     \* the length block does not check gone (:648)

Chunks == 0..(NChunks - 1)
Gens == 1..MaxEntries
None == -1
Owners == {None} \cup (0..MaxEntries)   \* 0: left on disk by an earlier run of the app
Halves == 1..2                          \* a chunk's bytes, in two halves; a connection can break between them
Versions == 1..2                        \* the file on the server before and after ServerChanges replaces it
Whole(v) == <<<<1, v>>, <<2, v>>>>      \* a part that holds both halves of one file version, in place
Min(S) == CHOOSE x \in S : \A y \in S : x <= y

VARIABLES
    folder, lenFile, chunkFile, partFile,   \* File(dir, key) and its length, <n>, <n>.part files, by owner
    mapped, created,                        \* entries[key] (:48), and how many Entry objects exist
    gone, present, lenKnown, writing, written, syncing, demand, fatal,   \* Entry fields (:123-154), one demand
    fpc, fpos, fstart, fcancel, fquiet,     \* each entry's filler thread; fquiet: no demand change since its request
    data, server,                           \* the <<half, version>>s written to each part, in file order; the version on the server
    kept, keptVer,                          \* each entry's KeptPart, always of one half (:136), and its version
    fresume, franged, fver, fhalf,          \* the request asks for the rest of kept; the response is a 206, its version, its next half
    cpc, cent, cpos, cfile, late,           \* the ScratchServer request; late: its read deadline passed
    dpc, dent, dseen,                       \* the delete(key) call; dseen: entries that existed when it read the map
    ev                                      \* the Events of the last step, which the checks forbid

disk == <<folder, lenFile, chunkFile, partFile, data>>
entryVars == <<gone, present, lenKnown, writing, written, syncing, demand, fatal>>
resumeVars == <<server, kept, keptVer, fresume, franged, fver, fhalf>>
fillerVars == <<fpc, fpos, fstart, fcancel, fquiet, resumeVars>>
clientVars == <<cpc, cent, cpos, cfile, late>>
deleterVars == <<dpc, dent, dseen>>
vars == <<disk, mapped, created, entryVars, fillerVars, clientVars, deleterVars, ev>>

Events == {"truncate", "length", "move", "delete-part", "delete-newer", "delete-open", "refetch", "mixed"}

TypeOK ==
    /\ folder \in BOOLEAN
    /\ lenFile \in Owners
    /\ chunkFile \in [Chunks -> Owners]
    /\ partFile \in [Chunks -> Owners]
    /\ mapped \in 0..MaxEntries /\ created \in 0..MaxEntries
    /\ gone \in [Gens -> BOOLEAN] /\ fatal \in [Gens -> BOOLEAN] /\ lenKnown \in [Gens -> BOOLEAN]
    /\ present \in [Gens -> SUBSET Chunks]
    /\ writing \in [Gens -> Chunks \cup {None}] /\ written \in [Gens -> 0..2]
    /\ syncing \in [Gens -> Chunks \cup {None}]
    /\ demand \in [Gens -> Chunks \cup {None}]
    /\ fpc \in [Gens -> {"none", "pick", "header", "decide", "open", "write", "commit", "finally"}]
    /\ fpos \in [Gens -> Chunks] /\ fstart \in [Gens -> Chunks]
    /\ fcancel \in [Gens -> BOOLEAN] /\ fquiet \in [Gens -> BOOLEAN]
    /\ cpc \in {"idle", "demand", "check", "read", "got", "close"}
    /\ cent \in 0..MaxEntries /\ cpos \in Chunks /\ cfile \in {"chunk", "part"} /\ late \in BOOLEAN
    /\ dpc \in {"idle", "release", "remove", "files"} /\ dent \in 0..MaxEntries /\ dseen \in 0..MaxEntries
    /\ data \in [Chunks -> UNION {[1..n -> Halves \X Versions] : n \in 0..3}] /\ server \in Versions
    /\ kept \in [Gens -> Chunks \cup {None}] /\ keptVer \in [Gens -> Versions]
    /\ \A g \in Gens : kept[g] = None \/ (kept[g] # writing[g] /\ kept[g] # syncing[g])      \* :136
    /\ fresume \in [Gens -> BOOLEAN] /\ franged \in [Gens -> BOOLEAN] /\ fver \in [Gens -> Versions] /\ fhalf \in [Gens -> 1..3]
    /\ ev \subseteq Events

\* computeTarget (:456-477) with demand position d and fatal flag f; one demand, wanting the rest of the file.
TargetOf(g, d, f) ==
    IF gone[g] \/ f \/ d = None THEN None                                   \* :457
    ELSE IF ~lenKnown[g] THEN d                                             \* :460-462
    ELSE LET missing == {i \in Chunks : i >= d /\ i \notin present[g] /\ i # syncing[g]}   \* :228-231
         IN IF missing = {} THEN None ELSE Min(missing)
Target(g) == TargetOf(g, demand[g], fatal[g])

\* No chunk of the open call is written or stored yet (requested is fstart): it may still wait for its headers.
Waiting(g) == fpc[g] \in {"header", "decide"} /\ fstart[g] \notin present[g] /\ fstart[g] # syncing[g]

\* wake() after the demand changes (:262-276): a fetch nobody wants is cancelled.
Wake(g, d, f) ==
    LET next == TargetOf(g, d, f)
        unwanted == IF writing[g] # None THEN next # writing[g]
                    ELSE Waiting(g) /\ next # None /\ next # fstart[g]
    IN IF unwanted THEN [fcancel EXCEPT ![g] = TRUE] ELSE fcancel

\* fill() calls fetch again at once when fetch returns normally (:498). If no demand changed since
\* the request and the target is still the chunk it asked for, from the same half (k is the kept chunk
\* after this step), the next request gets the same answer.
ReturnEvWith(g, k) == IF fquiet[g] /\ Target(g) = fstart[g] /\ (k = fstart[g]) = fresume[g] THEN {"refetch"} ELSE {}
ReturnEv(g) == ReturnEvWith(g, kept[g])

HasBytes == \E i \in Chunks : chunkFile[i] # None \/ partFile[i] # None
NewerThan(o, g) == o # None /\ o > g

Init ==
    /\ folder \in BOOLEAN
    /\ lenFile = IF folder THEN 0 ELSE None
    /\ chunkFile \in [Chunks -> IF folder THEN {None, 0} ELSE {None}]
    /\ partFile = [i \in Chunks |-> None]
    /\ mapped = 0 /\ created = 0
    /\ gone = [g \in Gens |-> FALSE] /\ present = [g \in Gens |-> {}]
    /\ lenKnown = [g \in Gens |-> FALSE] /\ writing = [g \in Gens |-> None]
    /\ data = [i \in Chunks |-> <<>>] /\ server = 1
    /\ kept = [g \in Gens |-> None] /\ keptVer = [g \in Gens |-> 1] /\ fresume = [g \in Gens |-> FALSE]
    /\ franged = [g \in Gens |-> FALSE] /\ fver = [g \in Gens |-> 1] /\ fhalf = [g \in Gens |-> 1]
    /\ written = [g \in Gens |-> 0] /\ syncing = [g \in Gens |-> None] /\ demand = [g \in Gens |-> None]
    /\ fatal = [g \in Gens |-> FALSE]
    /\ fpc = [g \in Gens |-> "none"] /\ fpos = [g \in Gens |-> 0]
    /\ fstart = [g \in Gens |-> 0] /\ fcancel = [g \in Gens |-> FALSE] /\ fquiet = [g \in Gens |-> FALSE]
    /\ cpc = "idle" /\ cent = 0 /\ cpos = 0 /\ cfile = "chunk" /\ late = FALSE
    /\ dpc = "idle" /\ dent = 0 /\ dseen = 0
    /\ ev = {}

-----------------------------------------------------------------------------
\* The request: ScratchServer.serve (ScratchServer.kt:86-166).

\* entry() (:63-66) returns the mapped entry, or creates one whose init (:123-127, :180-190) reads the
\* folder: chunk files become present, the length file gives the length, leftover parts are deleted.
Lookup ==
    /\ cpc = "idle"
    /\ \/ /\ mapped # 0                                                     \* :65
          /\ cent' = mapped
          /\ UNCHANGED <<disk, mapped, created, present, lenKnown>>
       \/ /\ mapped = 0
          /\ created < MaxEntries
          /\ LET g == created + 1 IN
             /\ created' = g /\ mapped' = g /\ cent' = g
             /\ present' = [present EXCEPT ![g] = {i \in Chunks : chunkFile[i] # None}]    \* :184
             /\ lenKnown' = [lenKnown EXCEPT ![g] = lenFile # None]                        \* :125
             /\ partFile' = [i \in Chunks |-> None]                                        \* :186
             /\ data' = [i \in Chunks |-> <<>>]
             /\ chunkFile' = [i \in Chunks |-> IF chunkFile[i] = None THEN None ELSE g]
             /\ lenFile' = IF lenFile = None THEN None ELSE g
             /\ UNCHANGED folder
    /\ cpc' = "demand"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, gone, writing, written, demand, fatal, fillerVars, cpos, cfile, late, deleterVars>>

\* demand() (:237-254) at a chunk the player asks for. On a removed entry it throws, and the
\* server answers 404 (ScratchServer.kt:119-120).
Demand ==
    /\ cpc = "demand"
    /\ IF gone[cent]                                                        \* :239
       THEN /\ cpc' = "idle"
            /\ UNCHANGED <<demand, fatal, fpc, fcancel, fquiet, cpos, late>>
       ELSE \E c \in Chunks :
            /\ demand' = [demand EXCEPT ![cent] = c]                        \* :242
            /\ fatal' = [fatal EXCEPT ![cent] = FALSE]                      \* :244
            /\ fpc' = IF fpc[cent] = "none" THEN [fpc EXCEPT ![cent] = "pick"] ELSE fpc   \* :248
            /\ fcancel' = Wake(cent, c, FALSE)                              \* :252
            /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
            /\ cpos' = c /\ late' = FALSE /\ cpc' = "check"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, written, fpos, fstart, cent, cfile, deleterVars, resumeVars>>

\* readInternal's check under the entry lock (:338-351) finds bytes to read.
ReadFind ==
    /\ cpc = "check"
    /\ ~gone[cent]                                                          \* :340
    /\ \/ lenKnown[cent] /\ cpos \in present[cent] /\ cfile' = "chunk"      \* :343
       \/ ~(lenKnown[cent] /\ cpos \in present[cent])
          /\ (syncing[cent] = cpos \/ (writing[cent] = cpos /\ written[cent] > 0)) /\ cfile' = "part"       \* :348
    /\ cpc' = "read"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, late, deleterVars>>

\* The same check throws (:340-356).
ReadFail ==
    /\ cpc = "check"
    /\ LET hasData == (lenKnown[cent] /\ cpos \in present[cent]) \/ syncing[cent] = cpos \/ (writing[cent] = cpos /\ written[cent] > 0)
       IN \/ gone[cent]                                                     \* :340
          \/ ~hasData /\ fatal[cent]                                        \* :349
          \/ ~hasData /\ late                                               \* :353-356
    /\ cpc' = "close"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

ReadFile == IF cfile = "chunk" THEN chunkFile[cpos] ELSE partFile[cpos]

\* FileChannel.open and read outside the lock (:369-374).
ReadOpen ==
    /\ cpc = "read"
    /\ ReadFile # None
    /\ cpc' = "got"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

\* The file went away between the check and the open: NoSuchFileException, or AccessDeniedException
\* on Windows while a delete is pending (:375-381). Retried until the deadline.
ReadRetry ==
    /\ cpc = "read"
    /\ ReadFile = None
    /\ cpc' = IF late /\ ~PreFixNoDeadline THEN "close" ELSE "check"        \* :380
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

\* System.currentTimeMillis() passes the read's deadline (:333).
Tick ==
    /\ cpc \in {"check", "read"}
    /\ ~late
    /\ late' = TRUE
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cpc, cent, cpos, cfile, deleterVars>>

\* The next read call: demand.moveTo the next chunk (ScratchServer.kt:161, Scratch.kt:112-116), with a new deadline.
ReadNext ==
    /\ cpc = "got"
    /\ cpos + 1 \in Chunks
    /\ LET d == IF demand[cent] = None THEN None ELSE cpos + 1 IN           \* None: dropped by HangUp
       /\ demand' = [demand EXCEPT ![cent] = d]
       /\ fcancel' = Wake(cent, d, fatal[cent])                             \* :115
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ cpos' = cpos + 1 /\ late' = FALSE /\ cpc' = "check"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, written, fatal, fpc, fpos, fstart, cent, cfile, deleterVars, resumeVars>>

\* The player hung up while its request is still served: dropOnHangUp's thread drops the demand a moment later,
\* and the request thread carries on until a read or write fails.
HangUp ==
    /\ cpc \in {"check", "read", "got"}
    /\ demand[cent] # None
    /\ demand' = [demand EXCEPT ![cent] = None]                             \* :257
    /\ fcancel' = Wake(cent, None, fatal[cent])                             \* :259
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, written, fatal, fpc, fpos, fstart, clientVars, deleterVars, resumeVars>>

\* demand.use ends (ScratchServer.kt:122): the body is sent, a read threw, or the player hung up.
Close ==
    /\ cpc \in {"got", "close"}
    /\ demand' = [demand EXCEPT ![cent] = None]                             \* :257
    /\ fcancel' = Wake(cent, None, fatal[cent])                             \* :259
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ cpc' = "idle"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, written, fatal, fpc, fpos, fstart, cent, cpos, cfile, late, deleterVars, resumeVars>>

-----------------------------------------------------------------------------
\* Scratch.delete(key) (:73-92), from eviction, clearBuffer, or a deleted download.

\* Reads entries[key] (:74). Not finding one, it skips release (:75).
DelLookup ==
    /\ dpc = "idle"
    /\ DeleteFindsEntry => mapped # 0
    /\ dent' = mapped
    /\ dseen' = created
    /\ dpc' = IF mapped = 0 THEN "remove" ELSE "release"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, clientVars>>

\* release() (:278-283) refuses while a demand is open.
DelRefused ==
    /\ dpc = "release"
    /\ demand[dent] # None                                                  \* :280
    /\ dpc' = "idle"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, clientVars, dent, dseen>>

\* release() shuts the entry down (:285-292): gone, and its call cancelled.
DelRelease ==
    /\ dpc = "release"
    /\ demand[dent] = None                                                  \* :280
    /\ gone' = [gone EXCEPT ![dent] = TRUE]                                 \* :287
    /\ fcancel' = [fcancel EXCEPT ![dent] = TRUE]                           \* :290
    /\ dpc' = "remove"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, present, lenKnown, writing, written, demand, fatal, fpc, fpos, fstart, fquiet, clientVars, dent, dseen, resumeVars>>

\* deleteRecursively (:83-88; the rename out of the way is one step, and the trash is nobody's). "delete-open": an entry still has a demand open. "delete-newer": a file
\* belongs to an entry created after this delete read the map.
RemoveFolder ==
    /\ ev' = (IF HasBytes /\ \E g \in Gens : ~gone[g] /\ demand[g] # None THEN {"delete-open"} ELSE {})
             \cup (IF NewerThan(lenFile, dseen) \/ \E i \in Chunks : NewerThan(chunkFile[i], dseen) \/ NewerThan(partFile[i], dseen)
                   THEN {"delete-newer"} ELSE {})
    /\ folder' = FALSE /\ lenFile' = None
    /\ chunkFile' = [i \in Chunks |-> None] /\ partFile' = [i \in Chunks |-> None] /\ data' = [i \in Chunks |-> <<>>]

\* Under the Scratch lock, the same lock entry() takes (:78-89): an entry() since DelLookup makes
\* delete return false (:80); else entries.remove(key) and deleteRecursively.
DelRemove ==
    /\ dpc = "remove"
    /\ IF mapped # dent /\ ~PreFixDeleteNoRecheck                          \* :80
       THEN /\ dpc' = "idle" /\ ev' = {} /\ UNCHANGED <<disk, mapped>>
       ELSE /\ mapped' = 0                                                  \* :81
            /\ IF PreFixDeleteUnlocked
               THEN /\ dpc' = "files" /\ ev' = {} /\ UNCHANGED disk
               ELSE /\ RemoveFolder /\ dpc' = "idle"
    /\ UNCHANGED <<created, entryVars, fillerVars, clientVars, dent, dseen>>

\* Before 5beae1e, deleteRecursively ran after the lock was released.
DelFiles ==
    /\ dpc = "files"
    /\ RemoveFolder
    /\ dpc' = "idle"
    /\ UNCHANGED <<mapped, created, entryVars, fillerVars, clientVars, dent, dseen>>

-----------------------------------------------------------------------------
\* The filler thread of entry g: fill() (:479-538) and fetch() (:614-742).

\* fill() picks a target (:481-484) and fetch() creates the call (:617-622). A call made after the
\* entry is gone is not cancelled; HeaderArrives covers that by ignoring the cancel.
Pick(g) ==
    /\ fpc[g] = "pick"
    /\ Target(g) # None                                                     \* :484
    /\ fstart' = [fstart EXCEPT ![g] = Target(g)]
    /\ fresume' = [fresume EXCEPT ![g] = kept[g] = Target(g)]               \* :615
    /\ fcancel' = [fcancel EXCEPT ![g] = FALSE]
    /\ fquiet' = [fquiet EXCEPT ![g] = TRUE]
    /\ fpc' = [fpc EXCEPT ![g] = "header"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, server, kept, keptVer, franged, fver, fhalf, clientVars, deleterVars>>

FillerExit(g) ==
    /\ fpc[g] = "pick"
    /\ Target(g) = None
    /\ demand[g] = None \/ gone[g]                                          \* :488
    /\ fpc' = [fpc EXCEPT ![g] = "none"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

LengthBlock(g) ==
    /\ IF lenKnown[g]                                                       \* :651
       THEN /\ ev' = {} /\ UNCHANGED <<folder, lenFile, lenKnown>>
       ELSE /\ folder' = TRUE                                               \* :653
            /\ lenFile' = g                                                 \* :654
            /\ lenKnown' = [lenKnown EXCEPT ![g] = TRUE]                    \* :658
            /\ ev' = IF NewerThan(lenFile, g) THEN {"length"} ELSE {}

\* A 206 whose file version is not the kept part's, or a part that is not as long as recorded (:635).
StaleKept(g) ==
    \/ server # keptVer[g] /\ ~PreFixNoVersionCheck
    \/ Len(data[fstart[g]]) # 1

\* dropKept (:550): a gone entry leaves the file.
DropKept(g) ==
    LET i == kept[g] IN
    /\ kept' = [kept EXCEPT ![g] = None]
    /\ IF ~gone[g] \/ PreFixNoGoneCheck
       THEN /\ partFile' = [partFile EXCEPT ![i] = None]
            /\ data' = [data EXCEPT ![i] = <<>>]
            /\ ev' = IF NewerThan(partFile[i], g) THEN {"delete-part"} ELSE ReturnEvWith(g, None)
       ELSE /\ UNCHANGED <<partFile, data>> /\ ev' = ReturnEvWith(g, None)

\* The response headers arrive, possibly before a cancel (:623-645), from the file now on the server.
\* A stale kept part is dropped and fetch returns (:635). Otherwise the length block runs under the
\* entry lock (:646-663). A gone entry returns (:648); else mkdirs and the length file.
HeaderArrives(g) ==
    /\ fpc[g] = "header"
    /\ \E r \in (IF IgnoresRange THEN {FALSE} ELSE IF ServerChanges THEN BOOLEAN ELSE {TRUE}) :
       /\ franged' = [franged EXCEPT ![g] = r]
       /\ fver' = [fver EXCEPT ![g] = server]
       /\ fhalf' = [fhalf EXCEPT ![g] = IF r /\ fresume[g] THEN 2 ELSE 1]
       /\ fpos' = [fpos EXCEPT ![g] = IF r THEN fstart[g] ELSE 0]           \* :627-640
       /\ IF r /\ fresume[g] /\ StaleKept(g)
          THEN /\ fpc' = [fpc EXCEPT ![g] = "pick"]
               /\ DropKept(g)
               /\ UNCHANGED <<folder, lenFile, lenKnown>>
          ELSE /\ UNCHANGED <<partFile, data, kept>>
               /\ IF gone[g] /\ ~PreFixLengthNoGone                         \* :648
                  THEN /\ fpc' = [fpc EXCEPT ![g] = "pick"] /\ ev' = ReturnEv(g)
                       /\ UNCHANGED <<folder, lenFile, lenKnown>>
                  ELSE /\ fpc' = [fpc EXCEPT ![g] = "decide"]
                       /\ LengthBlock(g)
    /\ UNCHANGED <<syncing, chunkFile, mapped, created, gone, present, writing, written, demand, fatal, fstart, fcancel, fquiet, server, keptVer, fresume, clientVars, deleterVars>>

\* A cancelled call throws (:519-521); writing is -1 here, so the finally block has nothing to do.
CallFails(g) ==
    /\ fpc[g] = "header"
    /\ fcancel[g]
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

Have(g) == fpos[g] \in present[g]                                         \* :675

\* The response continues the kept part of the chunk the request asked for (:677).
Resumed(g) == fresume[g] /\ franged[g] /\ fpos[g] = fstart[g]

\* FileOutputStream(partFile(i), resumed) (:684-687): creates the part, truncates the one at that path, or appends to it.
\* With no folder it throws StorageError, and with onStorageFull() false the entry fails (:499-510).
Open(g, i) ==
    IF folder
    THEN /\ partFile' = [partFile EXCEPT ![i] = g]
         /\ data' = IF Resumed(g) THEN data ELSE [data EXCEPT ![i] = <<>>]
         /\ ev' = IF NewerThan(partFile[i], g) THEN {"truncate"} ELSE {}
         /\ fpc' = [fpc EXCEPT ![g] = "write"]
         /\ UNCHANGED fatal
    ELSE /\ fatal' = [fatal EXCEPT ![g] = TRUE]
         /\ fpc' = [fpc EXCEPT ![g] = "finally"]
         /\ ev' = {} /\ UNCHANGED <<partFile, data>>

\* The body reaches chunk i = fpos and the target is i (:676-688): under the same lock, which a
\* target of i shows the entry is not gone, the part is opened (Open).
StartChunk(g) ==
    /\ fpc[g] = "decide"
    /\ ~Have(g)
    /\ Target(g) = fpos[g]
    /\ writing' = [writing EXCEPT ![g] = fpos[g]]
    /\ written' = [written EXCEPT ![g] = IF Resumed(g) THEN 1 ELSE 0]
    /\ kept' = IF kept[g] = fpos[g] THEN [kept EXCEPT ![g] = None] ELSE kept
    /\ IF PreFixOpenUnlocked
       THEN /\ fpc' = [fpc EXCEPT ![g] = "open"] /\ ev' = {}
            /\ UNCHANGED <<partFile, data, fatal>>
       ELSE Open(g, fpos[g])
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, demand, fpos, fstart, fcancel, fquiet, server, keptVer, fresume, franged, fver, fhalf, clientVars, deleterVars>>

\* A 200 response sends chunks before the wanted one. Missing ones before the target are skipped
\* (:689), and so are present ones (:675, :693-701). The bytes are read and dropped.
SkipAhead(g) == ~franged[g] /\ Target(g) # None /\ fpos[g] < Target(g) /\ ~PreFixNoSkip    \* :689
Skips(g) == (~franged[g] /\ Have(g)) \/ (~Have(g) /\ SkipAhead(g))

SkipChunk(g) ==
    /\ fpc[g] = "decide"
    /\ Skips(g)
    /\ IF fpos[g] + 1 \in Chunks
       THEN /\ fpos' = [fpos EXCEPT ![g] = fpos[g] + 1] /\ ev' = {}
            /\ UNCHANGED fpc
       ELSE /\ fpc' = [fpc EXCEPT ![g] = "pick"] /\ ev' = ReturnEv(g)        \* :668, :742
            /\ UNCHANGED fpos
    /\ UNCHANGED <<disk, mapped, created, entryVars, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

\* Reading the skipped bytes on a cancelled call throws (:697-698).
SkipFails(g) ==
    /\ fpc[g] = "decide"
    /\ Skips(g)
    /\ fcancel[g]
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

\* fetch returns (:690, :695): the chunk here is not wanted. writing is -1, so finally does nothing.
StopFetch(g) ==
    /\ fpc[g] = "decide"
    /\ \/ Have(g) /\ franged[g]                                          \* :695
       \/ ~Have(g) /\ Target(g) # fpos[g] /\ ~SkipAhead(g)                  \* :690
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ ev' = ReturnEv(g)
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

\* A body read on a cancelled call throws (:706-707).
BodyFails(g) ==
    /\ fpc[g] = "write"
    /\ fcancel[g]
    /\ fpc' = [fpc EXCEPT ![g] = "finally"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

\* Before this fix the part was opened after leaving the lock, with no gone check.
OpenPart(g) ==
    /\ fpc[g] = "open"
    /\ Open(g, writing[g])
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, writing, written, demand, fpos, fstart, fcancel, fquiet, resumeVars, clientVars, deleterVars>>

\* What write() adds to the open part. A part that was deleted or replaced since keeps the bytes to itself.
AddToPart(g, halves) ==
    LET i == writing[g] IN
    data' = IF partFile[i] = g THEN [data EXCEPT ![i] = @ \o halves] ELSE data

\* The first half of the chunk lands, and the connection may break before the rest (BodyBreaks).
WritePart(g) ==
    /\ fpc[g] = "write"
    /\ fhalf[g] = 1 /\ written[g] = 0
    /\ AddToPart(g, <<<<1, fver[g]>>>>)
    /\ fhalf' = [fhalf EXCEPT ![g] = 2]
    /\ written' = [written EXCEPT ![g] = 1]                                 \* :719
    /\ IF Target(g) = writing[g]                                            \* :723
       THEN /\ ev' = {} /\ UNCHANGED fpc
       ELSE /\ ev' = ReturnEv(g) /\ fpc' = [fpc EXCEPT ![g] = "finally"]
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, partFile, mapped, created, gone, present, lenKnown, writing, demand, fatal, fpos, fstart, fcancel, fquiet, server, kept, keptVer, fresume, franged, fver, clientVars, deleterVars>>

\* The rest of the chunk's bytes go out through the open stream; after each write the lock re-checks the target
\* (:718-724), so a chunk nobody wants any more is left as a part.
WriteChunk(g) ==
    /\ fpc[g] = "write"
    /\ AddToPart(g, IF fhalf[g] = 1 THEN Whole(fver[g]) ELSE <<<<2, fver[g]>>>>)
    /\ fhalf' = [fhalf EXCEPT ![g] = 1]
    /\ written' = [written EXCEPT ![g] = 2]                                 \* :719
    /\ IF Target(g) = writing[g]                                            \* :723
       THEN fpc' = [fpc EXCEPT ![g] = "commit"]
       ELSE fpc' = [fpc EXCEPT ![g] = "finally"]
    /\ ev' = IF Target(g) = writing[g] THEN {} ELSE ReturnEv(g)
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, partFile, mapped, created, gone, present, lenKnown, writing, demand, fatal, fpos, fstart, fcancel, fquiet, server, kept, keptVer, fresume, franged, fver, clientVars, deleterVars>>

\* The connection breaks: backOff (:563) calls keepPart (:541), which deletes an older kept part and keeps
\* this one, or drops it when the entry is gone or no 206 brought it. The wait is not modeled, since any
\* change of demand can end it; the reader that fails meanwhile is ReadFail after Tick.
BodyBreaks(g) ==
    /\ fpc[g] = "write"
    /\ LET i == writing[g]
           mine == ~gone[g] \/ PreFixNoGoneCheck
           keep == mine /\ written[g] > 0 /\ franged[g]
           lost == IF keep THEN {kept[g]} \ {None} ELSE IF mine THEN {i} ELSE {}
       IN /\ partFile' = [c \in Chunks |-> IF c \in lost THEN None ELSE partFile[c]]
          /\ data' = [c \in Chunks |-> IF c \in lost THEN <<>> ELSE data[c]]
          /\ kept' = IF keep THEN [kept EXCEPT ![g] = i] ELSE kept
          /\ keptVer' = IF keep THEN [keptVer EXCEPT ![g] = fver[g]] ELSE keptVer
          /\ ev' = IF \E c \in lost : NewerThan(partFile[c], g) THEN {"delete-part"} ELSE {}
    /\ writing' = [writing EXCEPT ![g] = None]
    /\ written' = [written EXCEPT ![g] = 0]
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, demand, fatal, fpos, fstart, fcancel, fquiet, server, fresume, franged, fver, fhalf, clientVars, deleterVars>>

\* The whole chunk is handed to a store thread (:728-739), which waits for the one before it (:730).
\* A gone entry leaves the part (:731).
HandOff(g) ==
    /\ fpc[g] = "commit"
    /\ syncing[g] = None \/ gone[g]                                         \* :730
    /\ LET i == writing[g] IN
       IF gone[g] /\ ~PreFixNoGoneCheck                                     \* :731
       THEN /\ fpc' = [fpc EXCEPT ![g] = "finally"]
            /\ UNCHANGED <<syncing, writing, written, fpos>>
       ELSE /\ syncing' = [syncing EXCEPT ![g] = i]                         \* :733
            /\ writing' = [writing EXCEPT ![g] = None]
            /\ written' = [written EXCEPT ![g] = 0]
            /\ IF i + 1 \in Chunks
               THEN /\ fpos' = [fpos EXCEPT ![g] = i + 1] /\ fpc' = [fpc EXCEPT ![g] = "decide"]
               ELSE /\ fpc' = [fpc EXCEPT ![g] = "pick"] /\ UNCHANGED fpos
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, gone, present, lenKnown, demand, fatal, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

\* The store thread, synced, takes the entry lock (:590-603): a gone entry leaves the part (:591); else
\* the part becomes the chunk (:594-596). A failed rename reaches the filler as a StorageError
\* (:599, :575-579), folded here into fatal, and cancels its fetch (:602). The sync itself (:585)
\* changes no file: it opens an existing part without creating or truncating one.
Store(g) ==
    /\ syncing[g] # None
    /\ LET i == syncing[g] IN
       IF gone[g] /\ ~PreFixNoGoneCheck                                     \* :591
       THEN /\ ev' = {}
            /\ UNCHANGED <<chunkFile, partFile, data, present, fatal, fcancel>>
       ELSE IF partFile[i] = None                                           \* :597-600
       THEN /\ fatal' = [fatal EXCEPT ![g] = TRUE]
            /\ fcancel' = Wake(g, demand[g], TRUE)
            /\ ev' = {}
            /\ UNCHANGED <<chunkFile, partFile, data, present>>
       ELSE /\ chunkFile' = [chunkFile EXCEPT ![i] = partFile[i]]           \* :594
            /\ partFile' = [partFile EXCEPT ![i] = None]
            /\ data' = [data EXCEPT ![i] = <<>>]
            /\ ev' = (IF NewerThan(partFile[i], g) \/ NewerThan(chunkFile[i], g) THEN {"move"} ELSE {})
                     \cup (IF \E v \in Versions : data[i] = Whole(v) THEN {} ELSE {"mixed"})
            /\ present' = [present EXCEPT ![g] = @ \cup {i}]               \* :595
            /\ UNCHANGED <<fatal, fcancel>>
    /\ syncing' = [syncing EXCEPT ![g] = None]                              \* :601
    /\ UNCHANGED <<folder, lenFile, mapped, created, gone, lenKnown, writing, written, demand, fpc, fpos, fstart, fquiet, clientVars, deleterVars, resumeVars>>

\* finally (:523-529): a gone entry leaves the part, since the folder may be a newer entry's (:535).
Finally(g) ==
    /\ fpc[g] = "finally"
    /\ LET i == writing[g] IN
       IF (~gone[g] \/ PreFixNoGoneCheck) /\ partFile[i] # None             \* :535
       THEN /\ partFile' = [partFile EXCEPT ![i] = None]
            /\ data' = [data EXCEPT ![i] = <<>>]
            /\ ev' = IF NewerThan(partFile[i], g) THEN {"delete-part"} ELSE {}
       ELSE /\ ev' = {} /\ UNCHANGED <<partFile, data>>
    /\ writing' = [writing EXCEPT ![g] = None]                              \* :536
    /\ written' = [written EXCEPT ![g] = 0]
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, demand, fatal, fpos, fstart, fcancel, fquiet, clientVars, deleterVars, resumeVars>>

-----------------------------------------------------------------------------
Serving == Demand \/ ReadFind \/ ReadFail \/ ReadOpen \/ ReadRetry \/ ReadNext \/ Close
Deleting == DelRefused \/ DelRelease \/ DelRemove \/ DelFiles
Filling(g) ==
    \/ Pick(g) \/ FillerExit(g) \/ HeaderArrives(g) \/ CallFails(g)
    \/ StartChunk(g) \/ SkipChunk(g) \/ SkipFails(g) \/ StopFetch(g) \/ BodyFails(g) \/ BodyBreaks(g)
    \/ OpenPart(g) \/ WritePart(g) \/ WriteChunk(g) \/ HandOff(g) \/ Finally(g)

\* Someone replaces the file on the server with another one of the same length.
Replace ==
    /\ ServerChanges /\ server = 1
    /\ server' = 2
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpc, fpos, fstart, fcancel, fquiet, kept, keptVer, fresume, franged, fver, fhalf, clientVars, deleterVars>>

\* Lookup and DelLookup start a new request or delete call, and HangUp ends one early; nothing forces them.
Next == Lookup \/ DelLookup \/ Tick \/ HangUp \/ Replace \/ Serving \/ Deleting \/ \E g \in Gens : Filling(g) \/ Store(g)

\* Time passes, and every thread that can run eventually runs.
Fairness == WF_vars(Tick) /\ WF_vars(Serving) /\ WF_vars(Deleting) /\ \A g \in Gens : WF_vars(Filling(g)) /\ WF_vars(Store(g))

Spec == Init /\ [][Next]_vars /\ Fairness

-----------------------------------------------------------------------------
\* Once a newer entry exists for the key, nothing done for an older entry truncates, replaces,
\* renames or deletes a file the newer entry created or took over.
OlderEntryKeepsOut == ev \cap {"truncate", "length", "move", "delete-part", "delete-newer"} = {}

\* An older entry's filler or store thread never renames or deletes a newer entry's part (the gone checks at :535, :591).
OldFillerLeavesParts == ev \cap {"move", "delete-part"} = {}

\* An older entry's filler never truncates a newer entry's part.
OldFillerNeverTruncates == "truncate" \notin ev

\* delete removes no bytes while a reader, buffer or download has the key open (:72).
DeleteSparesOpen == "delete-open" \notin ev

\* Every chunk stored holds both halves, in place, of one version of the file.
ChunksNotMixed == "mixed" \notin ev

\* fill() never sends the same request again at once because the last response stored nothing.
NoRequestLoop == "refetch" \notin ev

\* Every read call returns: data, end of file, or an exception.
ReadsReturn == (cpc \in {"check", "read"}) ~> (cpc \notin {"check", "read"})
=============================================================================
