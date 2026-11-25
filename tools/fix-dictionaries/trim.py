#!/usr/bin/env python3
"""Trim a FIX application dictionary, in QuickFIX's format, to the messages the connector uses (T-0136).

The connector's FIX 5.0 SP2 codecs are generated from a cut of the standard dictionary: the messages
a market-data session sends and reads, and every component and field they refer to, unchanged. The
rest of the standard's several hundred messages would add thousands of generated classes the
connector never uses.

The source is QuickFIX/J's FIX50SP2.xml, from org.quickfixj:quickfixj-messages-fix50sp2 (2.3.1 for
the cut in simulator-connector/src/main/resources/fix/FIX50SP2.xml), itself generated from the FIX
Trading Community's FIX Repository. Its header and trailer are empty: over FIXT.1.1 they come from the
session dictionary, FIXT11.xml.

Usage:
    trim.py <FIX50SP2.xml> <source description> <out.xml> <message name> [<message name> ...]

The connector's cut was made with:
    trim.py FIX50SP2.xml "QuickFIX/J's FIX50SP2.xml, org.quickfixj:quickfixj-messages-fix50sp2:2.3.1" \
        simulator-connector/src/main/resources/fix/FIX50SP2.xml \
        MarketDataRequest MarketDataSnapshotFullRefresh MarketDataIncrementalRefresh MarketDataRequestReject \
        SecurityStatusRequest SecurityStatus BusinessMessageReject
"""

import sys
import xml.etree.ElementTree as ET


def referenced(element, components, fields, seen_components, seen_fields):
    """Collect every field and component an element refers to, components recursively."""
    for child in element:
        name = child.get("name")
        if child.tag == "field":
            seen_fields.add(name)
        elif child.tag == "group":
            seen_fields.add(name)
            referenced(child, components, fields, seen_components, seen_fields)
        elif child.tag == "component":
            if name not in seen_components:
                seen_components.add(name)
                referenced(components[name], components, fields, seen_components, seen_fields)


def main(argv):
    if len(argv) < 5:
        sys.exit(__doc__)
    source, described, target, wanted = argv[1], argv[2], argv[3], argv[4:]
    root = ET.parse(source).getroot()
    components = {c.get("name"): c for c in root.find("components")}
    fields = {f.get("name"): f for f in root.find("fields")}
    messages = {m.get("name"): m for m in root.find("messages")}
    missing = [name for name in wanted if name not in messages]
    if missing:
        sys.exit("not in " + source + ": " + ", ".join(missing))

    seen_components, seen_fields = set(), set()
    for part in ("header", "trailer"):
        referenced(root.find(part), components, fields, seen_components, seen_fields)
    for name in wanted:
        referenced(messages[name], components, fields, seen_components, seen_fields)

    for message in list(root.find("messages")):
        if message.get("name") not in wanted:
            root.find("messages").remove(message)
    for component in list(root.find("components")):
        if component.get("name") not in seen_components:
            root.find("components").remove(component)
    for field in list(root.find("fields")):
        if field.get("name") not in seen_fields:
            root.find("fields").remove(field)

    ET.indent(root, space="  ")
    comment = ("Cut of the standard FIX 5.0 SP2 dictionary by tools/fix-dictionaries/trim.py (T-0136): "
               + ", ".join(wanted) + ", and every component and field they refer to, unchanged. "
               + "Source: " + described + ".")
    with open(target, "w", encoding="utf-8") as out:
        out.write('<?xml version="1.0" encoding="UTF-8"?>\n<!-- ' + comment + " -->\n")
        out.write(ET.tostring(root, encoding="unicode"))
        out.write("\n")


if __name__ == "__main__":
    main(sys.argv)
