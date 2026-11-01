#!/usr/bin/env python3
"""Generate a scenario bundle's instrument table from an exchange's public symbol directory (T-0088).

The symbols are real: every stock listed on the exchange, from Nasdaq Trader's symbol directory
(https://www.nasdaqtrader.com/dynamic/SymDir/), with ETFs, test issues, warrants, rights, SPAC-style units,
preferreds and notes left out; a partnership's units, which trade as its equity, are kept. The figures are synthetic: the directory gives no price, size or
volume, so each stock's price, daily volatility and spread are drawn from a log-normal model by
tier, from a hash of its symbol, so that the same directory always gives the same table.

Usage:
    generate.py nasdaq <nasdaqlisted.txt> <instruments.csv>

The model, by NASDAQ market tier (median, and the standard deviation of its logarithm):

    tier  name           price          daily volatility   spread
    Q     Global Select  $60   (0.9)    2.0%   (0.35)      5 bp  (0.6)
    G     Global Market  $15   (0.9)    3.5%   (0.35)      25 bp (0.6)
    S     Capital Market $4    (1.0)    6.0%   (0.4)       80 bp (0.6)

Prices are floored at $1.00, since the market has one tick an instrument (a cent), and capped at
$2,000; a spread is at least one cent. A log-normal model by tier was the user's choice on 2026-10-30;
the medians and spreads of the logarithms are the simulator's, marked synthetic.
"""

import csv
import hashlib
import math
import re
import sys

# NASDAQ's market tiers: (name, (price median, sigma), (volatility % median, sigma), (spread bp median, sigma)).
NASDAQ_TIERS = {
    "Q": ("Global Select", (60.0, 0.9), (2.0, 0.35), (5.0, 0.6)),
    "G": ("Global Market", (15.0, 0.9), (3.5, 0.35), (25.0, 0.6)),
    "S": ("Capital Market", (4.0, 1.0), (6.0, 0.4), (80.0, 0.6)),
}
MIN_PRICE = 1.00
MAX_PRICE = 2000.00
TICK = 0.01

# Listings that are not common stock, by the words of their security names: depositary warrants (ADW) among them.
NOT_STOCK = re.compile(
    r"\b(warrants?|rights?|units?|preferred|notes?|debentures?|subordinated|"
    r"depositary shares? representing (a )?fraction)\b|%|\(ADW\)",
    re.IGNORECASE)
# Depositary shares that are not American depositary shares: a fraction of a preferred share.
# A partnership's units ("Common Units representing Limited Partnership Interests") are its equity, and are kept;
# a SPAC's units ("- Units", a share with a warrant or right) are not. Decided with the user on 2026-11-01.
PARTNERSHIP_UNITS = re.compile(r"\bunits? representing limited partner(ship)? interests?\b", re.IGNORECASE)
PREFERRED_DEPOSITARY = re.compile(r"^(?!.*\bAmerican\b).*\bDepositary Shares?\b", re.IGNORECASE)


def gaussians(symbol, count):
    """Standard normal draws from a hash of the symbol: the same symbol, the same draws."""
    draws = []
    for i in range(count):
        digest = hashlib.sha256(f"{symbol}:{i}".encode()).digest()
        u1 = (int.from_bytes(digest[:8], "big") + 1) / (2 ** 64 + 1)
        u2 = int.from_bytes(digest[8:16], "big") / 2 ** 64
        draws.append(math.sqrt(-2.0 * math.log(u1)) * math.cos(2.0 * math.pi * u2))
    return draws


def log_normal(median_and_sigma, z):
    median, sigma = median_and_sigma
    return median * math.exp(sigma * z)


def nasdaq_rows(directory):
    with open(directory, newline="") as f:
        lines = [line for line in f if not line.startswith("File Creation Time")]
    created = ""
    with open(directory) as f:
        for line in f:
            if line.startswith("File Creation Time"):
                # MMDDYYYYHH:MM, as the directory writes it.
                stamp = line.split(":", 1)[1].strip().strip("|")
                created = f"{stamp[4:8]}-{stamp[0:2]}-{stamp[2:4]} {stamp[8:]} US Eastern"
    stocks = []
    for row in csv.DictReader(lines, delimiter="|"):
        if row["ETF"] != "N" or row["Test Issue"] != "N" or row.get("NextShares", "N") != "N":
            continue
        # The kind of security, after the issuer: "Preferred Bank - Common Stock" is a common stock.
        kind = row["Security Name"].split(" - ", 1)[1] if " - " in row["Security Name"] else row["Security Name"]
        if PARTNERSHIP_UNITS.search(kind):
            stocks.append(row)
            continue
        if NOT_STOCK.search(kind) or PREFERRED_DEPOSITARY.search(kind):
            continue
        stocks.append(row)
    return stocks, created


def figures(symbol, tier):
    _, price_model, vol_model, spread_model = NASDAQ_TIERS[tier]
    z_price, z_vol, z_spread = gaussians(symbol, 3)
    price = min(MAX_PRICE, max(MIN_PRICE, round(log_normal(price_model, z_price), 2)))
    volatility = round(log_normal(vol_model, z_vol), 2)
    spread = max(TICK / price * 1e4, log_normal(spread_model, z_spread))
    return price, volatility, round(spread, 2)


def write_nasdaq(directory, out):
    stocks, created = nasdaq_rows(directory)
    with open(directory, "rb") as f:
        raw = f.read()
    digest, size = hashlib.sha256(raw).hexdigest(), len(raw)
    counts = {tier: 0 for tier in NASDAQ_TIERS}
    rows = []
    for stock in stocks:
        tier = stock["Market Category"]
        if tier not in NASDAQ_TIERS:
            continue
        counts[tier] += 1
        price, volatility, spread = figures(stock["Symbol"], tier)
        rows.append((stock["Symbol"], f"{price:.2f}", tier, f"{volatility:.2f}", f"{spread:.2f}",
                     stock["Round Lot Size"], stock["Financial Status"]))
    with open(out, "w", newline="") as f:
        f.write(f"""# Every stock listed on NASDAQ (T-0088): the symbols are real, the figures are SYNTHETIC.
#
# Symbols: Nasdaq Trader's symbol directory, nasdaqlisted.txt, created {created}
# (https://www.nasdaqtrader.com/dynamic/SymDir/nasdaqlisted.txt; the copy used: {size} bytes, SHA-256
# {digest}), without ETFs, test issues, warrants,
# rights, SPAC-style units, preferreds and notes: {len(rows)} stocks, Global Select (Q) {counts['Q']}, Global Market (G)
# {counts['G']}, Capital Market (S) {counts['S']}. ADRs, partnership units, and issuers flagged for
# their financial status, are in.
#
# Figures: not market data. The directory gives no price, size or volume, so each stock's price, daily
# volatility and spread are drawn from a log-normal model by tier, from a hash of its symbol (the same
# symbol always gets the same figures): medians Q $60, 2.0%, 5 bp; G $15, 3.5%, 25 bp; S $4, 6.0%, 80 bp.
# Prices are at least $1.00 (the market has one tick an instrument) and at most $2,000; a spread is at
# least a cent. Generated by tools/instrument-tables/generate.py; do not edit by hand.
#
# Columns: symbol; price (starting); tier (NASDAQ market category: Q, G, S); daily_volatility_pct;
# spread_bps (typical inside spread); round_lot; financial_status (N normal; D deficient, E delinquent,
# H bankrupt, as the directory has them).
""")
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["symbol", "price", "tier", "daily_volatility_pct", "spread_bps", "round_lot",
                         "financial_status"])
        writer.writerows(rows)
    print(f"{out}: {len(rows)} stocks ({counts})", file=sys.stderr)


def main(argv):
    if len(argv) != 4 or argv[1] != "nasdaq":
        print(__doc__, file=sys.stderr)
        return 2
    write_nasdaq(argv[2], argv[3])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
