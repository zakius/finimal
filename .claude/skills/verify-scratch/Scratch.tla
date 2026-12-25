------------------------------- MODULE Scratch -------------------------------
\* A bare line number is Scratch.kt at the hashes in SKILL.md. Entries are numbered in the order
\* entry(key) creates them, so a higher number is a newer entry for the same key.
EXTENDS Integers, FiniteSets

CONSTANTS
    NChunks,               \* chunks in the file
    MaxEntries,            \* entries entry(key) may create in one run
    MaxParts,              \* MAX_PARTS
    Near,                  \* Scratch.near, in halves of a chunk
    DeleteFindsEntry,      \* TRUE: delete(key) runs only while an entry is in the map
    IgnoresRange,          \* TRUE: the server answers every Range request with 200 from byte 0
    ServerChanges,         \* TRUE: the file is replaced once by one of the same length, and any response may ignore Range or start elsewhere
    PreFixDeleteUnlocked,  \* Replays, all FALSE for the code: deleteRecursively after the lock (:109-120)
    PreFixNoGoneCheck,     \* no gone check at the hand-off (:823), the rename (:660) and in dropPart (:603)
    PreFixNoDeadline,      \* the failed-open retry ignores the deadline (:434)
    PreFixNoSkip,          \* no skipping to the target in a 200 response (:755)
    PreFixDeleteNoRecheck, \* delete does not check that entries[key] is still the one it read (:111)
    PreFixOpenUnlocked,    \* the part is opened after leaving the lock (:768)
    PreFixNoVersionCheck,  \* a part is continued without comparing the file's version (:751)
    PreFixStaysExact,      \* startOver leaves exact set (:609)
    PreFixLengthNoGone     \* the length block does not check gone (:715)

Chunks == 0..(NChunks - 1)
Gens == 1..MaxEntries
None == -1
Owners == {None} \cup (0..MaxEntries)   \* 0: left on disk by an earlier run of the app
Halves == 0..1                          \* a chunk's bytes, in two halves; a reader can start and a connection break between them
End == 2 * NChunks                      \* positions in the file count halves: half h of chunk i is 2 * i + h
Pos == 0..(End - 1)
ChunkOf(p) == p \div 2
HalfOf(p) == p % 2
Both(c) == {2 * c, 2 * c + 1}
Versions == 1..2                        \* the file on the server before and after ServerChanges replaces it
NoPart == 0
Unknown == 3                            \* the version of a part that a 200 response brought
Hole == 0                               \* a half nobody wrote: zeros
Min(S) == CHOOSE x \in S : \A y \in S : x <= y

VARIABLES
    folder, lenFile, chunkFile, partFile,   \* File(dir, key) and its length, <n>, <n>.part files, by owner
    mapped, created,                        \* entries[key] (:77), and how many Entry objects exist
    gone, present, lenKnown, writing, syncing, demand, fatal,   \* Entry fields (:154-194), one READ demand
    held, partVer, exact,                   \* Entry.parts: the positions they hold, and each Part.version; Entry.exact
    fpc, fpos, fstart, fstop, fat, fcancel, \* each entry's filler thread: its position, the request's range, Entry.at
    fquiet, fexact,                         \* no demand change since the request; exact at the request
    data, server,                           \* the version of each half in each part file; the version on the server
    franged, fver,                          \* the response is a 206, and its version
    cpc, cent, cpos, cfile, late,           \* the ScratchServer request; late: its read deadline passed
    dpc, dent, dseen,                       \* the delete(key) call; dseen: entries that existed when it read the map
    ev                                      \* the Events of the last step, which the checks forbid

disk == <<folder, lenFile, chunkFile, partFile, data>>
partVars == <<held, partVer, exact>>
entryVars == <<gone, present, lenKnown, writing, syncing, demand, fatal, partVars>>
responseVars == <<server, franged, fver>>
requestVars == <<fstart, fstop, fexact>>
fillerVars == <<fpc, fpos, fat, fcancel, fquiet, requestVars, responseVars>>
clientVars == <<cpc, cent, cpos, cfile, late>>
deleterVars == <<dpc, dent, dseen>>
vars == <<disk, mapped, created, entryVars, fillerVars, clientVars, deleterVars, ev>>

Events == {"overwrite", "length", "move", "delete-part", "delete-newer", "delete-open", "refetch", "mixed", "hole"}

TypeOK ==
    /\ folder \in BOOLEAN
    /\ lenFile \in Owners
    /\ chunkFile \in [Chunks -> Owners]
    /\ partFile \in [Chunks -> Owners]
    /\ mapped \in 0..MaxEntries /\ created \in 0..MaxEntries
    /\ gone \in [Gens -> BOOLEAN] /\ fatal \in [Gens -> BOOLEAN] /\ lenKnown \in [Gens -> BOOLEAN]
    /\ present \in [Gens -> SUBSET Chunks]
    /\ writing \in [Gens -> Chunks \cup {None}]
    /\ syncing \in [Gens -> Chunks \cup {None}]
    /\ demand \in [Gens -> Pos \cup {None}]
    /\ fpc \in [Gens -> {"none", "pick", "header", "decide", "open", "write", "commit", "finally"}]
    /\ fpos \in [Gens -> 0..End] /\ fstart \in [Gens -> Pos] /\ fstop \in [Gens -> 0..End]
    /\ fat \in [Gens -> 0..End \cup {None}] /\ fexact \in [Gens -> BOOLEAN]
    /\ fcancel \in [Gens -> BOOLEAN] /\ fquiet \in [Gens -> BOOLEAN]
    /\ cpc \in {"idle", "demand", "check", "read", "got", "close"}
    /\ cent \in 0..MaxEntries /\ cpos \in Pos /\ cfile \in {"chunk", "part"} /\ late \in BOOLEAN
    /\ dpc \in {"idle", "release", "remove", "files"} /\ dent \in 0..MaxEntries /\ dseen \in 0..MaxEntries
    /\ data \in [Chunks -> [Halves -> 0..2]] /\ server \in Versions
    /\ held \in [Gens -> SUBSET Pos] /\ partVer \in [Gens -> [Chunks -> 0..3]] /\ exact \in [Gens -> BOOLEAN]
    /\ franged \in [Gens -> BOOLEAN] /\ fver \in [Gens -> Versions]
    /\ ev \subseteq Events

Parts(g) == {i \in Chunks : partVer[g][i] # NoPart}

\* firstMissing (:268-281) over positions from p on, with parts holding h.
FirstMissing(g, h, p) ==
    LET missing == {q \in Pos : q >= p /\ q \notin h /\ ChunkOf(q) \notin present[g] /\ ChunkOf(q) # syncing[g]}
    IN IF missing = {} THEN End ELSE Min(missing)

\* computeTarget (:511-532) with demand position d, fatal flag f, exact flag x and parts holding h; one READ
\* demand, wanting the rest of the file.
TargetOf(g, d, f, x, h) ==
    IF gone[g] \/ f \/ d = None THEN None                                   \* :512
    ELSE IF ~lenKnown[g] THEN 2 * ChunkOf(d)                                \* :515-518
    ELSE LET p == FirstMissing(g, h, IF x THEN d ELSE 2 * ChunkOf(d))       \* :522
         IN IF p = End THEN None ELSE p
Target(g) == TargetOf(g, demand[g], fatal[g], exact[g], held[g])
\* isNear (:324): the call at position a gets to p sooner than a new request would. An answer that ignored the range
\* (:733) gets to every later byte.
IsNear(g, a, p) == p >= a /\ (p <= a + Near \/ (~franged[g] /\ fpc[g] \in {"decide", "open", "write", "commit"}))

\* wake() after the demand changes (:313-321): a call that doesn't get to the wanted byte is cancelled.
Wake(g, d, f) ==
    LET next == TargetOf(g, d, f, exact[g], held[g])
        unwanted == IF next = None THEN writing[g] # None ELSE fat[g] # None /\ ~IsNear(g, fat[g], next)
    IN IF unwanted THEN [fcancel EXCEPT ![g] = TRUE] ELSE fcancel

\* fill() calls fetch again at once when fetch returns normally (:553). If no demand changed since the
\* request, the next one asks for the same byte and nothing else changed, it gets the same answer.
ReturnEvWith(g, x, h) ==
    IF fquiet[g] /\ x = fexact[g] /\ TargetOf(g, demand[g], fatal[g], x, h) = fstart[g] THEN {"refetch"} ELSE {}
ReturnEv(g) == ReturnEvWith(g, exact[g], held[g])

HasBytes == \E i \in Chunks : chunkFile[i] # None \/ partFile[i] # None
NewerThan(o, g) == o # None /\ o > g

NoData == [i \in Chunks |-> [h \in Halves |-> Hole]]

Init ==
    /\ folder \in BOOLEAN
    /\ lenFile = IF folder THEN 0 ELSE None
    /\ chunkFile \in [Chunks -> IF folder THEN {None, 0} ELSE {None}]
    /\ partFile = [i \in Chunks |-> None]
    /\ mapped = 0 /\ created = 0
    /\ gone = [g \in Gens |-> FALSE] /\ present = [g \in Gens |-> {}]
    /\ lenKnown = [g \in Gens |-> FALSE] /\ writing = [g \in Gens |-> None]
    /\ data = NoData /\ server = 1
    /\ held = [g \in Gens |-> {}] /\ partVer = [g \in Gens |-> [i \in Chunks |-> NoPart]] /\ exact = [g \in Gens |-> TRUE]
    /\ franged = [g \in Gens |-> FALSE] /\ fver = [g \in Gens |-> 1]
    /\ syncing = [g \in Gens |-> None] /\ demand = [g \in Gens |-> None]
    /\ fatal = [g \in Gens |-> FALSE]
    /\ fpc = [g \in Gens |-> "none"] /\ fpos = [g \in Gens |-> 0]
    /\ fstart = [g \in Gens |-> 0] /\ fstop = [g \in Gens |-> End] /\ fat = [g \in Gens |-> None]
    /\ fexact = [g \in Gens |-> TRUE] /\ fcancel = [g \in Gens |-> FALSE] /\ fquiet = [g \in Gens |-> FALSE]
    /\ cpc = "idle" /\ cent = 0 /\ cpos = 0 /\ cfile = "chunk" /\ late = FALSE
    /\ dpc = "idle" /\ dent = 0 /\ dseen = 0
    /\ ev = {}

-----------------------------------------------------------------------------
\* The request: ScratchServer.serve (ScratchServer.kt:86-166).

\* entry() (:94-97) returns the mapped entry, or creates one whose init (:154-159, :215-225) reads the
\* folder: chunk files become present, the length file gives the length, leftover parts are deleted.
Lookup ==
    /\ cpc = "idle"
    /\ \/ /\ mapped # 0                                                     \* :96
          /\ cent' = mapped
          /\ UNCHANGED <<disk, mapped, created, present, lenKnown>>
       \/ /\ mapped = 0
          /\ created < MaxEntries
          /\ LET g == created + 1 IN
             /\ created' = g /\ mapped' = g /\ cent' = g
             /\ present' = [present EXCEPT ![g] = {i \in Chunks : chunkFile[i] # None}]    \* :219
             /\ lenKnown' = [lenKnown EXCEPT ![g] = lenFile # None]                        \* :156
             /\ partFile' = [i \in Chunks |-> None]                                        \* :221
             /\ data' = NoData
             /\ chunkFile' = [i \in Chunks |-> IF chunkFile[i] = None THEN None ELSE g]
             /\ lenFile' = IF lenFile = None THEN None ELSE g
             /\ UNCHANGED folder
    /\ cpc' = "demand"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, gone, writing, demand, fatal, partVars, fillerVars, cpos, cfile, late, deleterVars>>

\* demand() (:288-304) at a chunk the player asks for. On a removed entry it throws, and the
\* server answers 404 (ScratchServer.kt:119-120).
Demand ==
    /\ cpc = "demand"
    /\ IF gone[cent]                                                        \* :289
       THEN /\ cpc' = "idle"
            /\ UNCHANGED <<demand, fatal, fpc, fcancel, fquiet, cpos, late>>
       ELSE \E c \in Pos :
            /\ demand' = [demand EXCEPT ![cent] = c]                        \* :292
            /\ fatal' = [fatal EXCEPT ![cent] = FALSE]                      \* :294
            /\ fpc' = IF fpc[cent] = "none" THEN [fpc EXCEPT ![cent] = "pick"] ELSE fpc   \* :298-301
            /\ fcancel' = Wake(cent, c, FALSE)                              \* :302
            /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
            /\ cpos' = c /\ late' = FALSE /\ cpc' = "check"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, partVars, fpos, fat, requestVars, cent, cfile, deleterVars, responseVars>>

\* readInternal's check under the entry lock (:388-421).
InChunk == lenKnown[cent] /\ ChunkOf(cpos) \in present[cent]               \* :394
InPart == ~InChunk /\ (syncing[cent] = ChunkOf(cpos) \/ cpos \in held[cent])   \* :398

\* The chunk is whole: it is opened later, without the lock (ReadOpen).
ReadFind ==
    /\ cpc = "check"
    /\ ~gone[cent]                                                          \* :390
    /\ InChunk /\ cfile' = "chunk"
    /\ cpc' = "read"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, late, deleterVars>>

\* The bytes are in a part, which is opened under the same lock (:401). "hole": the file does not have them.
ReadPart ==
    /\ cpc = "check"
    /\ ~gone[cent]
    /\ InPart /\ cfile' = "part"
    /\ IF partFile[ChunkOf(cpos)] = None
       THEN /\ cpc' = IF late /\ ~PreFixNoDeadline THEN "close" ELSE "check"
            /\ ev' = {}
       ELSE /\ cpc' = "got"
            /\ ev' = IF data[ChunkOf(cpos)][HalfOf(cpos)] = Hole THEN {"hole"} ELSE {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, late, deleterVars>>

\* The same check throws (:404-412).
ReadFail ==
    /\ cpc = "check"
    /\ \/ gone[cent]
       \/ ~InChunk /\ ~InPart /\ (fatal[cent] \/ late)
    /\ cpc' = "close"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

\* FileChannel.open and read of a whole chunk, outside the lock (:423-428).
ReadOpen ==
    /\ cpc = "read"
    /\ chunkFile[ChunkOf(cpos)] # None
    /\ cpc' = "got"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

\* The file went away between the check and the open: NoSuchFileException, or AccessDeniedException
\* on Windows while a delete is pending (:429-436). Retried until the deadline.
ReadRetry ==
    /\ cpc = "read"
    /\ chunkFile[ChunkOf(cpos)] = None
    /\ cpc' = IF late /\ ~PreFixNoDeadline THEN "close" ELSE "check"        \* :434
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cent, cpos, cfile, late, deleterVars>>

\* System.currentTimeMillis() passes the read's deadline (:381).
Tick ==
    /\ cpc \in {"check", "read"}
    /\ ~late
    /\ late' = TRUE
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, cpc, cent, cpos, cfile, deleterVars>>

\* The next read call: demand.moveTo the next half (ScratchServer.kt:161, :143-147), with a new deadline. moveTo wakes the
\* filler only at the next chunk; waking it earlier changes nothing, because its target is no nearer than what is held.
ReadNext ==
    /\ cpc = "got"
    /\ cpos + 1 \in Pos
    /\ LET d == IF demand[cent] = None THEN None ELSE cpos + 1 IN           \* None: dropped by HangUp
       /\ demand' = [demand EXCEPT ![cent] = d]
       /\ fcancel' = Wake(cent, d, fatal[cent])                             \* :146
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ cpos' = cpos + 1 /\ late' = FALSE /\ cpc' = "check"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, partVars, fatal, fpc, fpos, fat, requestVars, cent, cfile, deleterVars, responseVars>>

\* The player hung up while its request is still served: dropOnHangUp's thread drops the demand a moment later, and the request
\* thread carries on until a read or write fails.
HangUp ==
    /\ cpc \in {"check", "read", "got"}
    /\ demand[cent] # None
    /\ demand' = [demand EXCEPT ![cent] = None]                             \* :307
    /\ fcancel' = Wake(cent, None, fatal[cent])                             \* :309
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, partVars, fatal, fpc, fpos, fat, requestVars, clientVars, deleterVars, responseVars>>

\* demand.use ends (ScratchServer.kt:122): the body is sent, a read threw, or the player hung up.
Close ==
    /\ cpc \in {"got", "close"}
    /\ demand' = [demand EXCEPT ![cent] = None]                             \* :307
    /\ fcancel' = Wake(cent, None, fatal[cent])                             \* :309
    /\ fquiet' = [fquiet EXCEPT ![cent] = FALSE]
    /\ cpc' = "idle" /\ cent' = 0 /\ cpos' = 0 /\ cfile' = "chunk" /\ late' = FALSE   \* reset, like Return
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, gone, present, lenKnown, writing, partVars, fatal, fpc, fpos, fat, requestVars, deleterVars, responseVars>>

-----------------------------------------------------------------------------
\* Scratch.delete(key) (:104-123), from eviction, clearBuffer, or a deleted download.

\* Reads entries[key] (:105). Not finding one, it skips release (:106).
DelLookup ==
    /\ dpc = "idle"
    /\ DeleteFindsEntry => mapped # 0
    /\ dent' = mapped
    /\ dseen' = created
    /\ dpc' = IF mapped = 0 THEN "remove" ELSE "release"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, clientVars>>

\* release() (:327-331) refuses while a demand is open.
DelRefused ==
    /\ dpc = "release"
    /\ demand[dent] # None                                                  \* :328
    /\ dpc' = "idle"
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fillerVars, clientVars, dent, dseen>>

\* release() shuts the entry down (:334-340): gone, and its call cancelled.
DelRelease ==
    /\ dpc = "release"
    /\ demand[dent] = None                                                  \* :328
    /\ gone' = [gone EXCEPT ![dent] = TRUE]                                 \* :335
    /\ fcancel' = [fcancel EXCEPT ![dent] = fat[dent] # None]           \* :338
    /\ dpc' = "remove"
    /\ ev' = {}
    /\ UNCHANGED <<syncing, disk, mapped, created, present, lenKnown, writing, partVars, demand, fatal, fpc, fpos, fat, requestVars, fquiet, clientVars, dent, dseen, responseVars>>

\* deleteRecursively (:114-119; the rename out of the way is one step, and the trash is nobody's). "delete-open": an entry still has a demand open. "delete-newer": a file
\* belongs to an entry created after this delete read the map.
RemoveFolder ==
    /\ ev' = (IF HasBytes /\ \E g \in Gens : ~gone[g] /\ demand[g] # None THEN {"delete-open"} ELSE {})
             \cup (IF NewerThan(lenFile, dseen) \/ \E i \in Chunks : NewerThan(chunkFile[i], dseen) \/ NewerThan(partFile[i], dseen)
                   THEN {"delete-newer"} ELSE {})
    /\ folder' = FALSE /\ lenFile' = None
    /\ chunkFile' = [i \in Chunks |-> None] /\ partFile' = [i \in Chunks |-> None] /\ data' = NoData

\* Under the Scratch lock, the same lock entry() takes (:109-120): an entry() since DelLookup makes
\* delete return false (:111); else entries.remove(key) and deleteRecursively.
DelRemove ==
    /\ dpc = "remove"
    /\ IF mapped # dent /\ ~PreFixDeleteNoRecheck                          \* :111
       THEN /\ dpc' = "idle" /\ ev' = {} /\ UNCHANGED <<disk, mapped>>
       ELSE /\ mapped' = 0                                                  \* :112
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
\* The filler thread of entry g: fill() (:534-588) and fetch() (:683-834).

\* dropPart on every chunk in cs (:601-605): a gone entry leaves the files.
PartsWithout(g, cs) ==
    /\ held' = [held EXCEPT ![g] = @ \ UNION {Both(c) : c \in cs}]
    /\ partVer' = [partVer EXCEPT ![g] = [c \in Chunks |-> IF c \in cs THEN NoPart ELSE @[c]]]
    /\ IF ~gone[g] \/ PreFixNoGoneCheck                                     \* :603
       THEN /\ partFile' = [c \in Chunks |-> IF c \in cs THEN None ELSE partFile[c]]
            /\ data' = [c \in Chunks |-> IF c \in cs THEN [h \in Halves |-> Hole] ELSE data[c]]
       ELSE UNCHANGED <<partFile, data>>
DropEv(g, cs) ==
    IF (~gone[g] \/ PreFixNoGoneCheck) /\ \E c \in cs : NewerThan(partFile[c], g) THEN {"delete-part"} ELSE {}

\* endPart (:594-599): the part being written goes if its version is unknown, or if it is empty or whole.
Ended(g) ==
    LET c == writing[g] IN
    IF c = None \/ (partVer[g][c] # Unknown /\ Cardinality(held[g] \cap Both(c)) = 1) THEN {} ELSE {c}
EndPart(g) ==
    /\ PartsWithout(g, Ended(g))
    /\ writing' = [writing EXCEPT ![g] = None]

\* fill() picks a target (:538-541) and fetch() creates the call (:687-697), up to the bytes that follow the gap
\* in the same part. A call made after the entry is gone is not cancelled; HeaderArrives covers that by ignoring the cancel.
Pick(g) ==
    /\ fpc[g] = "pick"
    /\ Target(g) # None
    /\ LET t == Target(g) IN
       /\ fstart' = [fstart EXCEPT ![g] = t]
       /\ fstop' = [fstop EXCEPT ![g] = IF HalfOf(t) = 0 /\ t + 1 \in held[g] THEN t + 1 ELSE End]   \* :689
       /\ fat' = [fat EXCEPT ![g] = t]                                      \* :540
    /\ fexact' = [fexact EXCEPT ![g] = exact[g]]
    /\ fcancel' = [fcancel EXCEPT ![g] = FALSE]
    /\ fquiet' = [fquiet EXCEPT ![g] = TRUE]
    /\ fpc' = [fpc EXCEPT ![g] = "header"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, responseVars, clientVars, deleterVars>>

FillerExit(g) ==
    /\ fpc[g] = "pick"
    /\ Target(g) = None
    /\ demand[g] = None \/ gone[g]                                          \* :543
    /\ fpc' = [fpc EXCEPT ![g] = "none"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fat, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* fetch() is over with nothing being written: fill()'s finally has only the call to forget (:579-585).
\* What the thread knew about the request is reset, only to keep the number of states down.
Return(g) ==
    /\ fpc' = [fpc EXCEPT ![g] = "pick"]
    /\ fat' = [fat EXCEPT ![g] = None]
    /\ fpos' = [fpos EXCEPT ![g] = 0] /\ fstart' = [fstart EXCEPT ![g] = 0] /\ fstop' = [fstop EXCEPT ![g] = End]
    /\ fexact' = [fexact EXCEPT ![g] = TRUE] /\ franged' = [franged EXCEPT ![g] = FALSE] /\ fver' = [fver EXCEPT ![g] = 1]
    /\ fcancel' = [fcancel EXCEPT ![g] = FALSE] /\ fquiet' = [fquiet EXCEPT ![g] = FALSE]
    /\ UNCHANGED server

LengthBlock(g) ==
    IF lenKnown[g]                                                          \* :718
    THEN UNCHANGED <<folder, lenFile, lenKnown>>
    ELSE /\ folder' = TRUE
         /\ lenFile' = g
         /\ lenKnown' = [lenKnown EXCEPT ![g] = TRUE]

\* The response headers arrive, possibly before a cancel (:697-712), from the file now on the server: a 206 from the
\* wanted byte, a 200, or a 206 from another byte. The length block runs under the entry lock (:713-735): a gone entry
\* returns; else mkdirs and the length file, and an answer that can't be joined to the parts starts over (:730).
\* A 206 from another byte then returns (:736); at a chunk's start it is an error like a failed call (:707).
HeaderArrives(g) ==
    /\ fpc[g] = "header"
    /\ \E r \in (IF IgnoresRange THEN {"whole"} ELSE IF ServerChanges THEN {"range", "whole", "moved"} ELSE {"range"}) :
       /\ r = "moved" => HalfOf(fstart[g]) # 0
       /\ IF gone[g] /\ ~PreFixLengthNoGone                                 \* :715
          THEN /\ Return(g) /\ ev' = ReturnEv(g)
               /\ UNCHANGED <<folder, lenFile, lenKnown, partVars, partFile, data>>
          ELSE LET over == r # "range"
                   x == IF over THEN PreFixStaysExact /\ exact[g] ELSE exact[g]
               IN /\ LengthBlock(g)
                  /\ exact' = [exact EXCEPT ![g] = x]
                  /\ PartsWithout(g, IF over THEN Parts(g) ELSE {})
                  /\ ev' = (IF ~lenKnown[g] /\ NewerThan(lenFile, g) THEN {"length"} ELSE {})
                           \cup (IF over THEN DropEv(g, Parts(g)) ELSE {})
                           \cup (IF r = "moved" THEN ReturnEvWith(g, x, {}) ELSE {})
                  /\ IF r = "moved" THEN Return(g)
                     ELSE /\ fpc' = [fpc EXCEPT ![g] = "decide"]
                          /\ franged' = [franged EXCEPT ![g] = r = "range"]
                          /\ fver' = [fver EXCEPT ![g] = server]
                          /\ fpos' = [fpos EXCEPT ![g] = IF r = "whole" THEN 0 ELSE fstart[g]]
                          /\ fstop' = [fstop EXCEPT ![g] = IF r = "whole" THEN End ELSE @]
                          /\ fat' = [fat EXCEPT ![g] = IF r = "whole" THEN 0 ELSE @]   \* :733
                          /\ UNCHANGED <<fstart, fexact, fcancel, fquiet, server>>
    /\ UNCHANGED <<syncing, chunkFile, mapped, created, gone, present, writing, demand, fatal, clientVars, deleterVars>>

\* A cancelled call throws (:575-577); nothing is being written yet.
CallFails(g) ==
    /\ fpc[g] = "header"
    /\ fcancel[g]
    /\ Return(g)
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, clientVars, deleterVars>>

\* "decide" is the top of fetch's loop (:742), one step under the entry lock (:748-772).

\* The range is done.
FetchEnds(g) ==
    /\ fpc[g] = "decide"
    /\ fpos[g] >= fstop[g]
    /\ Return(g) /\ ev' = ReturnEv(g)
    /\ UNCHANGED <<disk, mapped, created, entryVars, clientVars, deleterVars>>

More(g) == fpc[g] = "decide" /\ fpos[g] < fstop[g]
ResponseVer(g) == IF franged[g] THEN fver[g] ELSE Unknown

\* The part of this chunk is of another version, or its file is gone (:751).
Stale(g) ==
    LET c == ChunkOf(fpos[g]) IN
    /\ partVer[g][c] # NoPart
    /\ \/ (partVer[g][c] # ResponseVer(g) /\ ~PreFixNoVersionCheck)
       \/ partFile[c] = None

\* startOver (:608-612). What follows in the code under the same lock is StartWrite, SkipAhead or StopFetch, here a
\* step of its own, because it reads the state this one leaves.
DropStale(g) ==
    /\ More(g) /\ Stale(g)
    /\ exact' = [exact EXCEPT ![g] = PreFixStaysExact /\ @]
    /\ PartsWithout(g, Parts(g))
    /\ ev' = DropEv(g, Parts(g))
    /\ UNCHANGED <<folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, writing, syncing, demand, fatal, fillerVars, clientVars, deleterVars>>

\* The wanted byte is one this response gets to (:753).
Reaches(g) ==
    LET next == Target(g) IN
    next # None /\ IF franged[g] THEN IsNear(g, fpos[g], next) ELSE next = fpos[g] \/ (next > fpos[g] /\ ~PreFixNoSkip)
\* A 200 runs to the wanted byte, a 206 over bytes that are here (:755).
SkipTo(g) == IF franged[g] THEN FirstMissing(g, held[g], fpos[g]) ELSE Target(g)

\* RandomAccessFile(partFile(i), "rw") (:768): creates the part or opens the one at that path. With no folder it
\* throws StorageError, and with onStorageFull() false the entry fails (:554-566).
Open(g, i) ==
    IF folder
    THEN /\ partFile' = [partFile EXCEPT ![i] = g]
         /\ ev' = IF NewerThan(partFile[i], g) THEN {"overwrite"} ELSE {}
         /\ fpc' = [fpc EXCEPT ![g] = "write"]
         /\ UNCHANGED fatal
    ELSE /\ fatal' = [fatal EXCEPT ![g] = TRUE]
         /\ fpc' = [fpc EXCEPT ![g] = "finally"]
         /\ ev' = {} /\ UNCHANGED partFile

\* A missing byte that is wanted, or near before the wanted one: its part is opened, a new one if there is none. newPart
\* (:617-623) drops another part when there are MaxParts, but not one the reader is in; here it may be any of them,
\* in the code it is the oldest.
StartWrite(g) ==
    /\ More(g) /\ ~Stale(g) /\ Reaches(g) /\ SkipTo(g) = fpos[g]
    /\ LET c == ChunkOf(fpos[g])
           read == IF demand[g] = None THEN {} ELSE {ChunkOf(demand[g])}
           full == partVer[g][c] = NoPart /\ Cardinality(Parts(g)) >= MaxParts
           choices == IF full /\ Parts(g) \ read # {} THEN {{d} : d \in Parts(g) \ read} ELSE {{}}
       IN \E dropped \in choices :
          /\ held' = [held EXCEPT ![g] = @ \ UNION {Both(d) : d \in dropped}]
          /\ partVer' = [partVer EXCEPT ![g] = [d \in Chunks |->
                IF d \in dropped THEN NoPart ELSE IF d = c /\ @[c] = NoPart THEN ResponseVer(g) ELSE @[d]]]
          /\ writing' = [writing EXCEPT ![g] = c]
          /\ data' = [d \in Chunks |-> IF d \in dropped THEN [h \in Halves |-> Hole] ELSE data[d]]
          /\ IF PreFixOpenUnlocked
             THEN /\ fpc' = [fpc EXCEPT ![g] = "open"] /\ ev' = {}
                  /\ partFile' = [d \in Chunks |-> IF d \in dropped THEN None ELSE partFile[d]]
                  /\ UNCHANGED fatal
             ELSE /\ folder /\ fpc' = [fpc EXCEPT ![g] = "write"]
                  /\ partFile' = [d \in Chunks |-> IF d \in dropped THEN None ELSE IF d = c THEN g ELSE partFile[d]]
                  /\ ev' = IF NewerThan(partFile[c], g) THEN {"overwrite"} ELSE {}
                  /\ UNCHANGED fatal
    /\ fat' = [fat EXCEPT ![g] = fpos[g]]
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, exact, demand, fpos, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* Without a folder, which needs a replayed race, the open fails.
OpenFails(g) ==
    /\ More(g) /\ ~Stale(g) /\ Reaches(g) /\ SkipTo(g) = fpos[g] /\ ~folder /\ ~PreFixOpenUnlocked
    /\ fatal' = [fatal EXCEPT ![g] = TRUE]
    /\ Return(g) /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, gone, present, lenKnown, writing, syncing, demand, partVars, clientVars, deleterVars>>

\* Bytes up to SkipTo are read and dropped (:756-760). The target is read again after each read, so a step may end at any
\* position before it; StopFetch follows when this response doesn't get to the new target.
SkipAhead(g) ==
    /\ More(g) /\ ~Stale(g) /\ Reaches(g) /\ SkipTo(g) > fpos[g]
    /\ \E p \in (fpos[g] + 1)..Min({SkipTo(g), fstop[g]}) :
          fpos' = [fpos EXCEPT ![g] = p] /\ fat' = [fat EXCEPT ![g] = p]       \* :780
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpc, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* Reading the skipped bytes on a cancelled call throws.
SkipFails(g) ==
    /\ fpc[g] = "decide"
    /\ fcancel[g]
    /\ Return(g)
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, clientVars, deleterVars>>

\* fetch returns (:753): this response doesn't get to the wanted byte.
StopFetch(g) ==
    /\ More(g) /\ ~Stale(g) /\ ~Reaches(g)
    /\ Return(g) /\ ev' = ReturnEv(g)
    /\ UNCHANGED <<disk, mapped, created, entryVars, clientVars, deleterVars>>

\* Before this fix the part was opened after leaving the lock, with no gone check.
OpenPart(g) ==
    /\ fpc[g] = "open"
    /\ Open(g, writing[g])
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, data, mapped, created, gone, present, lenKnown, writing, partVars, demand, fpos, fat, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* Half a chunk goes out through the open file, and then the lock is taken to record it and check the target
\* (:799-813). A part that was deleted or replaced since keeps the bytes to itself. The run ends at the chunk's
\* end, at bytes that are here, or at the end of the range.
WriteHalf(g) ==
    /\ fpc[g] = "write"
    /\ LET p == fpos[g]
           i == writing[g]
           h == held[g] \cup {p}
           next == TargetOf(g, demand[g], fatal[g], exact[g], h)
           runEnds == HalfOf(p) = 1 \/ p + 1 \in held[g] \/ p + 1 = fstop[g]
           wanted == next # None /\ IsNear(g, p + 1, next)
       IN /\ data' = IF partFile[i] = g THEN [data EXCEPT ![i][HalfOf(p)] = fver[g]] ELSE data
          /\ held' = [held EXCEPT ![g] = h]
          /\ fpos' = [fpos EXCEPT ![g] = p + 1]
          /\ fat' = [fat EXCEPT ![g] = p + 1]
          /\ IF runEnds THEN fpc' = [fpc EXCEPT ![g] = "commit"] /\ ev' = {}
             ELSE IF wanted THEN UNCHANGED fpc /\ ev' = {}
             ELSE /\ fpc' = [fpc EXCEPT ![g] = "finally"]                   \* :811
                  /\ ev' = ReturnEvWith(g, exact[g], IF partVer[g][i] = Unknown THEN h \ Both(i) ELSE h)
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, partFile, mapped, created, gone, present, lenKnown, writing, partVer, exact, demand, fatal, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* A body read on a cancelled call throws.
BodyFails(g) ==
    /\ fpc[g] = "write"
    /\ fcancel[g]
    /\ fpc' = [fpc EXCEPT ![g] = "finally"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpos, fat, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* The connection breaks: backOff ends the part (:634). The wait is not modeled, since any change of demand can end
\* it; the reader that fails meanwhile is ReadFail after Tick.
BodyBreaks(g) ==
    /\ fpc[g] = "write"
    /\ EndPart(g) /\ ev' = DropEv(g, Ended(g))
    /\ Return(g)
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, exact, demand, fatal, clientVars, deleterVars>>

\* The run of bytes is done but the chunk isn't whole (:817-820).
EndWrite(g) ==
    /\ fpc[g] = "commit"
    /\ ~Both(writing[g]) \subseteq held[g]
    /\ EndPart(g) /\ ev' = DropEv(g, Ended(g))
    /\ fpc' = [fpc EXCEPT ![g] = "decide"]
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, exact, demand, fatal, fpos, fat, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* The whole chunk is handed to a store thread (:821-831), which waits for the one before it (:822).
\* A gone entry leaves the part (:823).
HandOff(g) ==
    /\ fpc[g] = "commit"
    /\ Both(writing[g]) \subseteq held[g]
    /\ syncing[g] = None \/ gone[g]                                         \* :822
    /\ LET i == writing[g] IN
       IF gone[g] /\ ~PreFixNoGoneCheck                                     \* :823
       THEN /\ fpc' = [fpc EXCEPT ![g] = "finally"]
            /\ UNCHANGED <<syncing, writing, held, partVer>>
       ELSE /\ syncing' = [syncing EXCEPT ![g] = i]
            /\ writing' = [writing EXCEPT ![g] = None]
            /\ held' = [held EXCEPT ![g] = @ \ Both(i)]
            /\ partVer' = [partVer EXCEPT ![g][i] = NoPart]
            /\ fpc' = [fpc EXCEPT ![g] = "decide"]
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, gone, present, lenKnown, exact, demand, fatal, fpos, fat, fcancel, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* The store thread, synced, takes the entry lock (:659-672): a gone entry leaves the part (:660); else
\* the part becomes the chunk (:663-665). A failed rename reaches the filler as a StorageError
\* (:668), folded here into fatal, and cancels its fetch (:671). The sync itself (:654)
\* changes no file: it opens an existing part without creating or truncating one.
Store(g) ==
    /\ syncing[g] # None
    /\ LET i == syncing[g] IN
       IF gone[g] /\ ~PreFixNoGoneCheck                                     \* :660
       THEN /\ ev' = {}
            /\ UNCHANGED <<chunkFile, partFile, data, present, fatal, fcancel>>
       ELSE IF partFile[i] = None
       THEN /\ fatal' = [fatal EXCEPT ![g] = TRUE]
            /\ fcancel' = Wake(g, demand[g], TRUE)
            /\ ev' = {}
            /\ UNCHANGED <<chunkFile, partFile, data, present>>
       ELSE /\ chunkFile' = [chunkFile EXCEPT ![i] = partFile[i]]
            /\ partFile' = [partFile EXCEPT ![i] = None]
            /\ data' = [data EXCEPT ![i] = [h \in Halves |-> Hole]]
            /\ ev' = (IF NewerThan(partFile[i], g) \/ NewerThan(chunkFile[i], g) THEN {"move"} ELSE {})
                     \cup (IF data[i][0] = data[i][1] /\ data[i][0] # Hole THEN {} ELSE {"mixed"})
            /\ present' = [present EXCEPT ![g] = @ \cup {i}]
            /\ UNCHANGED <<fatal, fcancel>>
    /\ syncing' = [syncing EXCEPT ![g] = None]
    /\ UNCHANGED <<folder, lenFile, mapped, created, gone, lenKnown, writing, partVars, demand, fpc, fpos, fat, fquiet, requestVars, responseVars, clientVars, deleterVars>>

\* fill()'s finally ends the part being written (:579-585).
Finally(g) ==
    /\ fpc[g] = "finally"
    /\ EndPart(g) /\ ev' = DropEv(g, Ended(g))
    /\ Return(g)
    /\ UNCHANGED <<syncing, folder, lenFile, chunkFile, mapped, created, gone, present, lenKnown, exact, demand, fatal, clientVars, deleterVars>>

-----------------------------------------------------------------------------
Serving == Demand \/ ReadFind \/ ReadPart \/ ReadFail \/ ReadOpen \/ ReadRetry \/ ReadNext \/ Close
Deleting == DelRefused \/ DelRelease \/ DelRemove \/ DelFiles
Filling(g) ==
    \/ Pick(g) \/ FillerExit(g) \/ HeaderArrives(g) \/ CallFails(g)
    \/ FetchEnds(g) \/ DropStale(g) \/ StartWrite(g) \/ SkipAhead(g) \/ SkipFails(g) \/ StopFetch(g)
    \/ OpenFails(g) \/ OpenPart(g) \/ WriteHalf(g) \/ BodyFails(g) \/ BodyBreaks(g) \/ EndWrite(g) \/ HandOff(g) \/ Finally(g)

\* Someone replaces the file on the server with another one of the same length.
Replace ==
    /\ ServerChanges /\ server = 1
    /\ server' = 2
    /\ ev' = {}
    /\ UNCHANGED <<disk, mapped, created, entryVars, fpc, fpos, fat, requestVars, fcancel, fquiet, franged, fver, clientVars, deleterVars>>

\* Lookup and DelLookup start a new request or delete call, and HangUp ends one early; nothing forces them.
Next == Lookup \/ DelLookup \/ Tick \/ HangUp \/ Replace \/ Serving \/ Deleting \/ \E g \in Gens : Filling(g) \/ Store(g)

\* Time passes, and every thread that can run eventually runs.
Fairness == WF_vars(Tick) /\ WF_vars(Serving) /\ WF_vars(Deleting) /\ \A g \in Gens : WF_vars(Filling(g)) /\ WF_vars(Store(g))

Spec == Init /\ [][Next]_vars /\ Fairness

-----------------------------------------------------------------------------
\* Once a newer entry exists for the key, nothing done for an older entry opens to write, replaces,
\* renames or deletes a file the newer entry created or took over.
OlderEntryKeepsOut == ev \cap {"overwrite", "length", "move", "delete-part", "delete-newer"} = {}

\* An older entry's filler or store thread never renames or deletes a newer entry's part (the gone checks at :603, :660).
OldFillerLeavesParts == ev \cap {"move", "delete-part"} = {}

\* An older entry's filler never opens a newer entry's part to write to it.
OldFillerNeverOverwrites == "overwrite" \notin ev

\* delete removes no bytes while a reader, buffer or download has the key open (:103).
DeleteSparesOpen == "delete-open" \notin ev

\* Every chunk stored holds both halves, in place, of one version of the file.
ChunksNotMixed == "mixed" \notin ev

\* What an entry believes its parts hold is in their files, from the version it believes, so no reader gets a gap's
\* zeros and a later request for the same version adds to the right bytes.
PartsHoldTheirBytes ==
    /\ "hole" \notin ev
    /\ \A g \in Gens : ~gone[g] => \A p \in held[g] :
         LET v == data[ChunkOf(p)][HalfOf(p)] IN v # Hole /\ partVer[g][ChunkOf(p)] \in {v, Unknown}

\* A part of unknown version ends with the response that brought it, and a whole one becomes a chunk or goes: no
\* request would ever come back to it.
NoStuckPart == \A g \in Gens : \A i \in Chunks :
    /\ partVer[g][i] = Unknown => writing[g] = i
    /\ Both(i) \subseteq held[g] => writing[g] = i
    /\ (held[g] \cap Both(i) # {} => partVer[g][i] # NoPart)

\* newPart keeps the number of parts down: the ones it may not drop have the reader in them.
FewParts == \A g \in Gens : Cardinality(Parts(g)) <= MaxParts + 1

\* fill() never sends the same request again at once because the last response stored nothing.
NoRequestLoop == "refetch" \notin ev

\* Every read call returns: data, end of file, or an exception.
ReadsReturn == (cpc \in {"check", "read"}) ~> (cpc \notin {"check", "read"})
=============================================================================
