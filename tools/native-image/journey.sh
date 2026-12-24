#!/bin/bash
# One pass over the main desktop paths, for the tracing agent or to check a native build. Prints each step's result.
V=$(cd "$(dirname "$0")/../.." && pwd)/.claude/skills/verify-finimal/finimal-verify
s() { echo "== $*"; "$V" "$@" >/dev/null 2>&1 && echo ok || echo "FAILED: $*"; }
s shot j-libraries
s click Movies; s wait "Date added"; s click Unplayed; s shot j-unplayed; s click Unplayed
s click "Test Movie"; sleep 5; s shot j-play; s key space; s move 800 300; s wait "100%" 15; s shot j-paused
s key Right Right; s move 820 320; sleep 1; s key Escape; s wait "Date added"
s click "Test Movie"; s wait "Resumed at" 15; s shot j-resumed; s key Escape; s wait "Date added"
s click "Subs Test"; sleep 4; s key Page_Down; s key space; s move 800 300; s wait "100%" 15; s shot j-chapters
s key s; sleep 1; s shot j-subs; s key Escape; s wait "Date added"
s click "Seek & Hide"; sleep 4; s key Right Right Right; sleep 2; s shot j-seekhide; s key Escape; s wait "Date added"

s wait "Date added"; s rclick "Subs Test"; s wait "Mark"; s shot j-menu; s key Escape
# Marking must reach the server, both ways round, which also restores the item.
played() { "$V" api "/Items?ids=54f15171b8f4c52c08819d2f3d376614&enableUserData=true" | jq '.Items[0].UserData.Played'; }
for _ in 1 2; do
  before=$(played); s rclick "Subs Test"; s wait "Mark"; s click "Mark"
  echo "== the server has the mark"
  for _ in $(seq 10); do after=$(played); [ "$after" != "$before" ] && break; sleep 1; done
  [ -n "$after" ] && [ "$after" != "$before" ] && echo ok || echo "FAILED: Played is still $before on the server"
done
s xy 1364 132; s type hevc; s wait "Test (2021"; s key Escape; s key Escape; s wait Shows
s click Shows; s wait Dette; s click Dette; s wait "Season 2"; s click "Season 1"; s wait "Episode 1"; s shot j-season
s key Escape; s key Escape; s key Escape; s wait Movies
s xy 1268 132; s wait "Type to search"; s type subs; s wait "Subs Test"; s key ctrl+a ctrl+c ctrl+v ctrl+v; s wait subssubs; s key ctrl+a; s type zzzz; s wait "No results"; s key Escape; s wait Movies
s xy 1316 132; s wait "Accounts and PIN"; s shot j-settings; s click "Accounts and PIN"; s wait "Add account"; s shot j-accounts
s click "Add account"; s type test2; s key Tab; s type test; s key Return; s wait Movies 20; s shot j-test2
s restart; s wait "watching" 60; s shot j-restarted
