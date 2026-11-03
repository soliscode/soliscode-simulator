"""The off-the-run U.S. Treasury table (T-0116), from TreasuryDirect's public auction record.

The securities are real: fixed-coupon notes and bonds (no TIPS, no floating-rate notes) from TreasuryDirect's
auction record (https://www.treasurydirect.gov/TA_WS/securities/search), each by its first auction (a reopening
adds to an issue, it is not another), off the run as of the as-of date: not the latest issue of its original
term. Their coupon, maturity, issue date and CUSIP are the record's.

A ladder across the curve: from each original term, so many issues maturing from 2027 to 2055, evenly spaced
by maturity among those there are (LADDER below). 60 securities.

The figures are APPROXIMATE, not market data. The record gives each auction's yield, not today's:

    yield         the curve, from the latest auction's high yield of each original term on or before the
                  as-of date, interpolated linearly in years to maturity (flat beyond its ends), plus the
                  security's spread to the curve
    spread to the curve   off-the-run issues trade a little cheap to the curve: 0.5 bp, and 0.3 bp a year of
                  age, at most 4 bp
    price         the clean price at that yield, settling on the as-of date, semi-annual coupons, actual/actual
                  accrual; rounded to a whole 1/256 of a point
    duration      modified duration at that yield
    RFQ spread    a dealer's typical bid-offer to a client on RFQ: 0.6 bp of yield, and 0.05 bp a year of age,
                  times the duration, in basis points of the price; at least two ticks (a tick either side)
    RFQ size      a typical request, face value: $10 million to 5 years to maturity, $5 million to 10, $2
                  million beyond
    volatility    as Treasury OTR's: the duration times a daily yield move of 6 bp for the curve's level, 2 bp
                  for its slope (weighted by maturity, positive at the short end, negative at the long), and
                  0.5 bp of the security's own, added in quadrature
"""

import calendar
import datetime
import hashlib
import json
import math
import sys

# (original term, how many) in the ladder: 60 in all.
LADDER = [("2-Year", 6), ("3-Year", 6), ("5-Year", 9), ("7-Year", 9), ("10-Year", 10), ("20-Year", 8),
          ("30-Year", 12)]
FIRST_MATURITY = datetime.date(2027, 1, 1)
LAST_MATURITY = datetime.date(2055, 12, 31)
TICK = 1.0 / 256.0
# The slope factor's weight by years to maturity, as Treasury OTR's loadings have it; linear between.
SLOPE_WEIGHT = [(2.0, 1.0), (3.0, 0.75), (5.0, 0.4), (7.0, 0.1), (10.0, -0.15), (20.0, -0.6), (30.0, -0.8)]
LEVEL_BP, SLOPE_BP, OWN_BP = 6.0, 2.0, 0.5


def day(text):
    return datetime.date.fromisoformat(text[:10])


def years(start, end):
    return (end - start).days / 365.25


def add_months(d, months):
    month = d.month - 1 + months
    year = d.year + month // 12
    month = month % 12 + 1
    return datetime.date(year, month, min(d.day, calendar.monthrange(year, month)[1]))


def coupon_dates(maturity, settle):
    """The coupon dates after settlement, and the one before it, stepping back from maturity by six months.

    A coupon falls on the maturity's day of the month, or the month's last day when the maturity is on one
    (a 30th of April's note pays on the 31st of October).
    """
    end_of_month = maturity.day == calendar.monthrange(maturity.year, maturity.month)[1]
    dates = []
    k = 0
    while True:
        d = add_months(maturity, -6 * k)
        if end_of_month:
            d = d.replace(day=calendar.monthrange(d.year, d.month)[1])
        if d <= settle:
            return d, list(reversed(dates))
        dates.append(d)
        k += 1


def dirty_and_accrued(coupon_pct, maturity, settle, yield_pct):
    previous, dates = coupon_dates(maturity, settle)
    c = coupon_pct / 2.0
    y = yield_pct / 200.0
    period = (dates[0] - previous).days
    w = (dates[0] - settle).days / period
    pv = sum(c / (1.0 + y) ** (w + i) for i in range(len(dates))) + 100.0 / (1.0 + y) ** (w + len(dates) - 1)
    accrued = c * (settle - previous).days / period
    return pv, accrued


def clean_price(coupon_pct, maturity, settle, yield_pct):
    dirty, accrued = dirty_and_accrued(coupon_pct, maturity, settle, yield_pct)
    return dirty - accrued


def modified_duration(coupon_pct, maturity, settle, yield_pct):
    h = 0.01
    up, _ = dirty_and_accrued(coupon_pct, maturity, settle, yield_pct + h)
    down, _ = dirty_and_accrued(coupon_pct, maturity, settle, yield_pct - h)
    mid, _ = dirty_and_accrued(coupon_pct, maturity, settle, yield_pct)
    return (down - up) / (2.0 * h / 100.0) / mid


def interpolate(points, x):
    if x <= points[0][0]:
        return points[0][1]
    for (x0, y0), (x1, y1) in zip(points, points[1:]):
        if x <= x1:
            return y0 + (y1 - y0) * (x - x0) / (x1 - x0)
    return points[-1][1]


def term_years(term):
    return float(term.split("-")[0])


def fixed_coupon(record):
    return record["inflationProtected"] != "Yes" and record["floatingRate"] != "Yes"


def read(paths):
    records = []
    sources = []
    for path in paths:
        with open(path, "rb") as f:
            raw = f.read()
        sources.append((path, len(raw), hashlib.sha256(raw).hexdigest()))
        records.extend(json.loads(raw))
    return records, sources


def curve(records, as_of):
    """The latest auction's high yield of each original term in the ladder, by its years."""
    latest = {}
    for r in records:
        term = r["originalSecurityTerm"]
        if not fixed_coupon(r) or term not in dict(LADDER) or not r["highYield"] or day(r["issueDate"]) > as_of:
            continue
        if term not in latest or day(r["issueDate"]) > day(latest[term]["issueDate"]):
            latest[term] = r
    points = sorted((term_years(t), float(r["highYield"]), r) for t, r in latest.items())
    if len(points) != len(LADDER):
        raise SystemExit(f"the record has no auction on or before {as_of} for every term: {sorted(latest)}")
    return points


def ladder(records, as_of):
    """Each term's issues, first auctions only, off the run, maturing in the ladder's span; chosen evenly."""
    chosen = []
    for term, count in LADDER:
        issues = sorted((r for r in records if fixed_coupon(r) and r["reopening"] == "No"
                         and r["originalSecurityTerm"] == term and day(r["issueDate"]) <= as_of),
                        key=lambda r: (r["issueDate"], r["cusip"]))
        off_the_run = [r for r in issues[:-1] if FIRST_MATURITY <= day(r["maturityDate"]) <= LAST_MATURITY]
        off_the_run.sort(key=lambda r: (r["maturityDate"], r["cusip"]))
        if len(off_the_run) < count:
            raise SystemExit(f"{term}: {len(off_the_run)} off-the-run issues, fewer than {count}")
        picks = sorted({round(k * (len(off_the_run) - 1) / (count - 1)) for k in range(count)})
        chosen.extend((term, off_the_run[i]) for i in picks)
    chosen.sort(key=lambda pair: (pair[1]["maturityDate"], pair[1]["cusip"]))
    return chosen


def symbol(record):
    coupon = f"{float(record['interestRate']):.3f}".rstrip("0").rstrip(".")
    return f"T{coupon}-{record['maturityDate'][:10]}"


def figures(term, record, as_of, points):
    maturity = day(record["maturityDate"])
    issued = day(record["issueDate"])
    coupon = float(record["interestRate"])
    to_maturity = years(as_of, maturity)
    age = years(issued, as_of)
    spread_to_curve = min(4.0, 0.5 + 0.3 * age)
    yield_pct = interpolate([(x, y) for x, y, _ in points], to_maturity) + spread_to_curve / 100.0
    price = round(clean_price(coupon, maturity, as_of, yield_pct) / TICK) * TICK
    duration = modified_duration(coupon, maturity, as_of, yield_pct)
    # At least two ticks: a dealer quoting a tick either side of its value.
    rfq_spread = max((0.6 + 0.05 * age) * duration, 2.0 * TICK / price * 1e4)
    rfq_size = 10_000_000 if to_maturity <= 5.0 else 5_000_000 if to_maturity <= 10.0 else 2_000_000
    level = duration * LEVEL_BP / 100.0
    slope = duration * SLOPE_BP / 100.0 * interpolate(SLOPE_WEIGHT, to_maturity)
    own = duration * OWN_BP / 100.0
    volatility = math.sqrt(level * level + slope * slope + own * own)
    return {
        "symbol": symbol(record),
        "price": f"{price:.8f}".rstrip("0").rstrip("."),
        "cusip": record["cusip"],
        "security_type": "TNOTE" if record["securityType"] == "Note" else "TBOND",
        "original_term_years": f"{term_years(term):.0f}",
        "coupon_pct": f"{coupon:.3f}",
        "maturity": maturity.isoformat(),
        "issue_date": issued.isoformat(),
        "years_to_maturity": f"{to_maturity:.2f}",
        "age_years": f"{age:.2f}",
        "yield_pct": f"{yield_pct:.3f}",
        "spread_to_curve_bps": f"{spread_to_curve:.2f}",
        "duration": f"{duration:.2f}",
        "rfq_size": str(rfq_size),
        "rfq_spread_bps": f"{rfq_spread:.2f}",
        "daily_volatility_pct": f"{volatility:.4f}",
        "level_pct": f"{level:.4f}",
        "slope_pct": f"{slope:.4f}",
    }


COLUMNS = ["symbol", "price", "cusip", "security_type", "original_term_years", "coupon_pct", "maturity",
           "issue_date", "years_to_maturity", "age_years", "yield_pct", "spread_to_curve_bps", "duration",
           "rfq_size", "rfq_spread_bps", "daily_volatility_pct", "level_pct", "slope_pct"]


def write(as_of_text, notes, bonds, out, reference_out):
    as_of = datetime.date.fromisoformat(as_of_text)
    records, sources = read([notes, bonds])
    points = curve(records, as_of)
    rows = [figures(term, record, as_of, points) for term, record in ladder(records, as_of)]
    symbols = [row["symbol"] for row in rows]
    if len(set(symbols)) != len(symbols):
        raise SystemExit("two securities have the same symbol")
    counts = {term: sum(1 for row in rows if row["original_term_years"] == f"{term_years(term):.0f}")
              for term, _ in LADDER}
    record_lines = "\n".join(
        f"#   {name}: {size} bytes, SHA-256 {digest}" for name, size, digest in
        ((p.rsplit("/", 1)[-1], s, d) for p, s, d in sources))
    curve_line = ", ".join(f"{x:.0f}y {y:.3f}% ({r['issueDate'][:10]})" for x, y, r in points)
    ladder_line = ", ".join(f"{term_years(t):.0f}y {c}" for t, c in counts.items())
    with open(out, "w", newline="") as f:
        f.write(f"""# Off-the-run U.S. Treasuries (T-0116): the securities are real, the figures APPROXIMATE, as of {as_of}.
#
# Securities: TreasuryDirect's auction record (https://www.treasurydirect.gov/TA_WS/securities/search,
# securityType Note and Bond, by issue date), the copies used:
{record_lines}
# Fixed-coupon notes and bonds (no TIPS or FRNs), each by its first auction, off the run on {as_of}, maturing
# 2027 to 2055, evenly spaced by maturity within each original term: {ladder_line}; {len(rows)} in all.
# Coupon, maturity, issue date and CUSIP are the record's.
#
# Figures: not market data. The curve is each term's latest auction yield on or before {as_of}:
# {curve_line};
# linear in years to maturity. A security's yield is the curve's plus its spread to the curve (0.5 bp and 0.3 bp
# a year of age, at most 4); its price is the clean price at that yield, settling on {as_of}, to 1/256 of a
# point; the RFQ spread is (0.6 bp + 0.05 bp a year of age) of yield times the duration, at least two ticks
# (1/128 of a point); the RFQ size is $10 million to 5 years, $5 million to 10, $2 million beyond; the
# volatilities are Treasury OTR's rule (6 bp a
# day of level, 2 bp of slope, 0.5 bp of the security's own, times the duration).
# Generated by tools/instrument-tables/generate.py treasury; do not edit by hand.
#
# Columns: symbol (T<coupon>-<maturity>); price (clean, percent of par); cusip; security_type (FIX 167);
# original_term_years; coupon_pct; maturity; issue_date; years_to_maturity and age_years (on {as_of});
# yield_pct; spread_to_curve_bps; duration (modified); rfq_size (face, dollars); rfq_spread_bps (bid-offer, bp
# of price); daily_volatility_pct; level_pct and slope_pct (loadings on the curve's factors, percent a day).
""")
        f.write(",".join(COLUMNS) + "\n")
        for row in rows:
            f.write(",".join(row[c] for c in COLUMNS) + "\n")
    with open(reference_out, "w") as f:
        f.write(f"# Each security's reference data, for market.yaml's by-instrument: (T-0116): from {out.rsplit('/', 1)[-1]},\n"
                f"# by tools/instrument-tables/generate.py treasury; do not edit by hand.\n")
        f.write("by-instrument:\n")
        for row in rows:
            f.write(f"""  {row['symbol']}:
    reference:
      security-type: "{row['security_type']}"
      security-id: "{row['cusip']}"
      security-id-source: "CUSIP"
      coupon-rate: "{row['coupon_pct']}"
      maturity-date: "{row['maturity']}"
      issue-date: "{row['issue_date']}"
      currency: "USD"
""")
    print(f"{out}: {len(rows)} securities ({counts}); {reference_out}", file=sys.stderr)
