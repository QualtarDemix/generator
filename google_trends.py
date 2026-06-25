#!/usr/bin/env python3
"""
Fetch trending search terms from Google Trends.
Outputs one JSON line: {"today": [...], "week": [...]}

Sources:
  - India real-time trending (pn='IN')
  - Global real-time trending (pn='US' as proxy for global English)
  - India weekly top searches

Requires: pip3 install pytrends
"""
import json, sys, time

def fetch_trends():
    try:
        from pytrends.request import TrendReq
    except ImportError:
        print(json.dumps({"today": [], "week": [], "error": "pytrends not installed: pip3 install pytrends"}))
        return

    try:
        pt = TrendReq(hl='en-IN', tz=330, timeout=(10, 30), retries=2, backoff_factor=0.5)

        today = []
        week  = []
        seen  = set()

        def add_unique(terms, target):
            for t in terms:
                t = str(t).strip()
                if t and t.lower() not in seen:
                    seen.add(t.lower())
                    target.append(t)

        # ── Real-time trending: India ──────────────────────────────────────
        try:
            rt_in = pt.realtime_trending_searches(pn='IN')
            if rt_in is not None and not rt_in.empty and 'title' in rt_in.columns:
                add_unique(rt_in['title'].dropna().head(10).tolist(), today)
                print(f"[info] India real-time trends: {len(today)}", file=sys.stderr)
        except Exception as e:
            print(f"[warn] India realtime trends failed: {e}", file=sys.stderr)

        time.sleep(1)

        # ── Real-time trending: Global (US proxy) ──────────────────────────
        try:
            rt_us = pt.realtime_trending_searches(pn='US')
            if rt_us is not None and not rt_us.empty and 'title' in rt_us.columns:
                before = len(today)
                add_unique(rt_us['title'].dropna().head(10).tolist(), today)
                print(f"[info] Global real-time trends added: {len(today)-before}", file=sys.stderr)
        except Exception as e:
            print(f"[warn] Global realtime trends failed: {e}", file=sys.stderr)

        time.sleep(1)

        # ── Weekly trending: India ─────────────────────────────────────────
        try:
            wk_in = pt.trending_searches(pn='india')
            if wk_in is not None and not wk_in.empty:
                add_unique(wk_in[0].dropna().head(15).tolist(), week)
                print(f"[info] India weekly trends: {len(week)}", file=sys.stderr)
        except Exception as e:
            print(f"[warn] India weekly trends failed: {e}", file=sys.stderr)

        time.sleep(1)

        # ── Weekly trending: Global ────────────────────────────────────────
        try:
            wk_us = pt.trending_searches(pn='united_states')
            if wk_us is not None and not wk_us.empty:
                before = len(week)
                add_unique(wk_us[0].dropna().head(10).tolist(), week)
                print(f"[info] Global weekly trends added: {len(week)-before}", file=sys.stderr)
        except Exception as e:
            print(f"[warn] Global weekly trends failed: {e}", file=sys.stderr)

        print(json.dumps({"today": today, "week": week}), flush=True)

    except Exception as e:
        print(json.dumps({"today": [], "week": [], "error": str(e)}))
        print(f"[error] {e}", file=sys.stderr)

if __name__ == "__main__":
    fetch_trends()
