"""PreToolUse hook: refuse shell commands that would print or change ~/.m2/settings.xml.

It holds the user's credentials and the soliscode profile. Maven reads it itself and needs no
command that names it. The deny rules in settings.json match only command prefixes, so this hook
catches the file named anywhere in a reading or writing command. Exit 2 blocks the call.
"""
import json
import re
import sys

READERS = (r"cat|less|more|head|tail|grep|egrep|rg|sed|awk|perl|ruby|python3?|node|bat|view|nl|tac|"
           r"xxd|od|strings|base64|cp|mv|rsync|scp|tee|vi|vim|nano|emacs|open|diff|cmp|jq|xmllint|"
           r"curl|zip|tar|gzip|dd|source|\.")
NAMES_FILE = re.compile(r"(^|[\s|;&(`$])(" + READERS + r")\b[^|;&\n]*\.m2/settings\.xml")
REDIRECT = re.compile(r"[<>]\s*\S*\.m2/settings\.xml")
EFFECTIVE = re.compile(r"\beffective-settings\b")

try:
    event = json.load(sys.stdin)
except ValueError:
    sys.exit(0)  # never block on a malformed event
command = (event.get("tool_input") or {}).get("command") or ""
if NAMES_FILE.search(command) or REDIRECT.search(command) or EFFECTIVE.search(command):
    print("~/.m2/settings.xml holds credentials and the soliscode profile: never print or change it. "
          "Maven reads it without being told to; ask the user if something in it seems wrong.",
          file=sys.stderr)
    sys.exit(2)
sys.exit(0)
