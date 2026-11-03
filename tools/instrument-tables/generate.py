#!/usr/bin/env python3
"""Generate a scenario bundle's instrument table from an exchange's public symbol directory (T-0088).

The symbols are real: every stock listed on the exchange, from Nasdaq Trader's symbol directory
(https://www.nasdaqtrader.com/dynamic/SymDir/), with ETFs, test issues, warrants, rights, SPAC-style units,
preferreds and notes left out; a partnership's units, which trade as its equity, are kept. The figures are synthetic: the directory gives no price, size or
volume, so each stock's price, daily volatility and spread are drawn from a log-normal model by
tier, from a hash of its symbol, so that the same directory always gives the same table.

Usage:
    generate.py nasdaq <nasdaqlisted.txt> <instruments.csv>
    generate.py nyse <otherlisted.txt> <instruments.csv>
    generate.py treasury <as-of YYYY-MM-DD> <notes.json> <bonds.json> <instruments.csv> <by-instrument.yaml>

treasury (T-0116): off-the-run U.S. Treasuries from TreasuryDirect's auction record, with their figures
approximated from it; treasury.py, beside this file, says how.

The NASDAQ model, by NASDAQ market tier (median, and the standard deviation of its logarithm):

    tier  name           price          daily volatility   spread
    Q     Global Select  $60   (0.9)    2.0%   (0.35)      5 bp  (0.6)
    G     Global Market  $15   (0.9)    3.5%   (0.35)      25 bp (0.6)
    S     Capital Market $4    (1.0)    6.0%   (0.4)       80 bp (0.6)

NYSE (T-0090): otherlisted.txt's NYSE-listed issues (Exchange N), by the same rule. The directory gives
no tier, so each stock is given a size tier from a hash of its symbol, large a quarter of them, mid
35%, small 40% (decided with the user on 2026-11-01), and its figures by that tier:

    tier  name   share  price          daily volatility   spread
    L     large  25%    $90  (0.8)     1.6%   (0.3)       4 bp  (0.5)
    M     mid    35%    $35  (0.8)     2.4%   (0.35)      15 bp (0.6)
    S     small  40%    $12  (0.9)     3.8%   (0.4)       50 bp (0.6)

Prices are floored at $1.00, since the market has one tick an instrument (a cent), and capped at
$2,000; a spread is at least one cent. A log-normal model by tier was the user's choice on 2026-10-30;
the medians and spreads of the logarithms are the simulator's, marked synthetic.
"""

import csv
import hashlib
import math
import os
import re
import sys

# NASDAQ's market tiers: (name, (price median, sigma), (volatility % median, sigma), (spread bp median, sigma)).
NASDAQ_TIERS = {
    "Q": ("Global Select", (60.0, 0.9), (2.0, 0.35), (5.0, 0.6)),
    "G": ("Global Market", (15.0, 0.9), (3.5, 0.35), (25.0, 0.6)),
    "S": ("Capital Market", (4.0, 1.0), (6.0, 0.4), (80.0, 0.6)),
}
# NYSE's synthetic size tiers: (name, share of the stocks, price, volatility, spread), as NASDAQ_TIERS.
NYSE_TIERS = {
    "L": ("large", 0.25, (90.0, 0.8), (1.6, 0.3), (4.0, 0.5)),
    "M": ("mid", 0.35, (35.0, 0.8), (2.4, 0.35), (15.0, 0.6)),
    "S": ("small", 0.40, (12.0, 0.9), (3.8, 0.4), (50.0, 0.6)),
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
    return drawn_figures(symbol, price_model, vol_model, spread_model)


def drawn_figures(symbol, price_model, vol_model, spread_model):
    z_price, z_vol, z_spread = gaussians(symbol, 3)
    price = min(MAX_PRICE, max(MIN_PRICE, round(log_normal(price_model, z_price), 2)))
    volatility = round(log_normal(vol_model, z_vol), 2)
    spread = max(TICK / price * 1e4, log_normal(spread_model, z_spread))
    return price, volatility, round(spread, 2)


# otherlisted.txt has no " - " between the issuer and the kind of security, so NYSE's names are matched whole.
# Its symbols mark some kinds: $ a preferred (BAC$E), .U a SPAC-style unit, .W a warrant, .R a right; a
# share class (.A, .B) is a stock. An ADS is kept even when its name speaks of "the right to receive" shares.
NYSE_NOT_STOCK_SUFFIX = re.compile(r"\$|\.(U|W|WS|R|RT)$")
NYSE_NOT_STOCK = re.compile(
    r"\b(warrants?|rights?|units?|preferred|pfd|notes?|debentures?|subordinated|"
    r"dep(ositary)? sh(ares?|s)? (repstg|representing|rpstg)|depository shares?)\b|%|\(ADW\)",
    re.IGNORECASE)
# An ADR is a stock even when it holds a foreign issuer's preferred shares, which are its equity (ITUB, PBR.A).
NYSE_ADS = re.compile(r"\bAmerican Deposit[ao]ry (Shares?|Receipts?)\b|\bADS\b|\bADR\b", re.IGNORECASE)
# A fund listing as shares, even one investing in preferreds ("Preferred and Income Fund"); not its own notes
# or term preferreds, which carry a coupon or a series.
NYSE_FUND = re.compile(r"\bFund\b", re.IGNORECASE)
NYSE_NOT_FUND_SHARES = re.compile(r"%|\bSeries\b|\bTerm Preferred\b|\bNotes?\b", re.IGNORECASE)
# Units that are their issuer's equity: a partnership's ("Common Units representing Limited Partner Interests",
# "Limited Partnership Units", "L.P. Units", "Beneficial Unit Certificates ... limited partner"), and a trust's
# ("Units of Beneficial Interest", "Trust Units"). A SPAC's units consist "of one Class A share" and more; a
# "Corporate Unit" is a mandatory convertible.
NYSE_EQUITY_UNITS = re.compile(
    r"\bunits? representing limited partner(ship)? interests?\b|\blimited partner(ship)?\b|"
    r"\b(L\.?P\.?|Partners)\b.*\b(limited partnership )?units?\s*$|"
    r"\bunits of beneficial interest\b|\bTrust Units\s*$",
    re.IGNORECASE)
NYSE_NOT_EQUITY_UNIT = re.compile(r"preferred|consisting|%|corporate units?", re.IGNORECASE)
# A name ending in the common kinds is a stock, whatever words come before (Bank Nova Scotia's "Pfd 3 Ordinary
# Shares" are its ordinary shares).
NYSE_COMMON_KIND = re.compile(r"\b(common (stock|shares)|ordinary shares)\s*$", re.IGNORECASE)
# Debt that lists like a stock, whatever its name: structured products' trust certificates (STRATS, CorTS, PPlus),
# exchangeable debt (ZONES), and the Tennessee Valley Authority's power bonds.
NYSE_DEBT = re.compile(
    r"\b(STRATS|CorTS|ZONES|Tr Ctf|Trust Securities|Trust Certificates?|Tr Certs)\b|"
    r"\bTennessee Valley Authority\b",
    re.IGNORECASE)


def nyse_rows(directory):
    created = ""
    with open(directory) as f:
        lines = []
        for line in f:
            if line.startswith("File Creation Time"):
                stamp = line.split(":", 1)[1].strip().strip("|")
                created = f"{stamp[4:8]}-{stamp[0:2]}-{stamp[2:4]} {stamp[8:]} US Eastern"
            else:
                lines.append(line)
    stocks = []
    for row in csv.DictReader(lines, delimiter="|"):
        if row["Exchange"] != "N" or row["ETF"] != "N" or row["Test Issue"] != "N":
            continue
        if NYSE_NOT_STOCK_SUFFIX.search(row["ACT Symbol"]):
            continue
        name = row["Security Name"].strip()
        if re.search(r"\bwarrants?\b", name, re.IGNORECASE) or NYSE_DEBT.search(name):
            continue
        is_stock = (
            NYSE_ADS.search(name)
            or (NYSE_FUND.search(name) and not NYSE_NOT_FUND_SHARES.search(name))
            or (NYSE_EQUITY_UNITS.search(name) and not NYSE_NOT_EQUITY_UNIT.search(name))
            or (NYSE_COMMON_KIND.search(name) and "%" not in name)
            or not NYSE_NOT_STOCK.search(name))
        if is_stock:
            stocks.append(row)
    return stocks, created


def nyse_tier(symbol):
    """A size tier from a hash of the symbol, apart from the draws of its figures."""
    digest = hashlib.sha256(f"{symbol}:tier".encode()).digest()
    u = int.from_bytes(digest[:8], "big") / 2 ** 64
    cumulative = 0.0
    for tier, (_, share, _, _, _) in NYSE_TIERS.items():
        cumulative += share
        if u < cumulative:
            return tier
    return tier


def write_nyse(directory, out):
    stocks, created = nyse_rows(directory)
    with open(directory, "rb") as f:
        raw = f.read()
    digest, size = hashlib.sha256(raw).hexdigest(), len(raw)
    counts = {tier: 0 for tier in NYSE_TIERS}
    rows = []
    for stock in stocks:
        symbol = stock["ACT Symbol"]
        tier = nyse_tier(symbol)
        counts[tier] += 1
        _, _, price_model, vol_model, spread_model = NYSE_TIERS[tier]
        price, volatility, spread = drawn_figures(symbol, price_model, vol_model, spread_model)
        rows.append((symbol, f"{price:.2f}", tier, f"{volatility:.2f}", f"{spread:.2f}", stock["Round Lot Size"]))
    with open(out, "w", newline="") as f:
        f.write(f"""# Every stock listed on NYSE (T-0090): the symbols are real, the figures and the tiers are SYNTHETIC.
#
# Symbols: Nasdaq Trader's symbol directory, otherlisted.txt, created {created}
# (https://www.nasdaqtrader.com/dynamic/SymDir/otherlisted.txt; the copy used: {size} bytes, SHA-256
# {digest}), its NYSE-listed issues (Exchange N),
# without ETFs, test issues, warrants, rights, SPAC-style units, preferreds, notes, debentures, mortgage
# bonds, mandatory convertible units and structured products: {len(rows)} stocks.
# Common stocks, share classes (BRK.B), ADRs, partnerships' units, and funds and trusts that list as shares,
# are in.
#
# Tiers: not NYSE's. The directory gives none, so each stock is given a size tier from a hash of its symbol:
# large (L) {counts['L']}, mid (M) {counts['M']}, small (S) {counts['S']}, a quarter, 35% and 40% of them.
#
# Figures: not market data. The directory gives no price, size or volume, so each stock's price, daily
# volatility and spread are drawn from a log-normal model by tier, from a hash of its symbol (the same
# symbol always gets the same figures): medians L $90, 1.6%, 4 bp; M $35, 2.4%, 15 bp; S $12, 3.8%, 50 bp.
# Prices are at least $1.00 (the market has one tick an instrument) and at most $2,000; a spread is at
# least a cent. Generated by tools/instrument-tables/generate.py; do not edit by hand.
#
# Columns: symbol; price (starting); tier (synthetic size tier: L, M, S); daily_volatility_pct;
# spread_bps (typical inside spread); round_lot.
""")
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["symbol", "price", "tier", "daily_volatility_pct", "spread_bps", "round_lot"])
        writer.writerows(rows)
    print(f"{out}: {len(rows)} stocks ({counts})", file=sys.stderr)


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
    if len(argv) == 7 and argv[1] == "treasury":
        # treasury.py sits beside this file; found so however Python is run, and leaving no __pycache__ behind.
        sys.dont_write_bytecode = True
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import treasury
        treasury.write(*argv[2:])
        return 0
    writers = {"nasdaq": write_nasdaq, "nyse": write_nyse}
    if len(argv) != 4 or argv[1] not in writers:
        print(__doc__, file=sys.stderr)
        return 2
    writers[argv[1]](argv[2], argv[3])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
