#!/usr/bin/env python3
"""
TikTok keyword search via TikTokApi + Playwright.
Outputs one JSON line per video to stdout.

Usage:
    python3 tiktok_search.py --keywords "bhojpuri,haryanvi dance" --max-per-keyword 30 --max-duration 90
"""
import argparse
import asyncio
import json
import re
import sys

MAX_RETRIES = 2

def extract_tags(desc: str) -> list[str]:
    return re.findall(r'#(\w+)', desc)

async def search_keyword(api, keyword: str, max_results: int, min_duration: int, max_duration: int, seen: set, keyword_type: str = "fixed", min_views: int = 100000) -> list[dict]:
    videos = []
    cursor = 0
    per_page = min(30, max_results)

    for _ in range(3):  # max 3 pages
        if len(videos) >= max_results:
            break
        try:
            response = await api.make_request(
                url="https://www.tiktok.com/api/search/item/full/",
                params={
                    "keyword": keyword,
                    "count": per_page,
                    "cursor": cursor,
                    "source": "search_video",
                },
            )
        except Exception as e:
            print(f"[warn] keyword={keyword} cursor={cursor} error: {e}", file=sys.stderr)
            break

        items = response.get("item_list", [])
        if not items:
            break

        for v in items:
            vid_id = v.get("id", "")
            if not vid_id or vid_id in seen:
                continue
            seen.add(vid_id)

            vid  = v.get("video", {})
            dur  = vid.get("duration", 0)
            if dur > 0 and dur < min_duration:
                continue
            if dur > max_duration:
                continue

            stats  = v.get("stats", {})
            plays  = stats.get("playCount", 0)
            if plays > 0 and plays < min_views:
                continue
            author = v.get("author", {})
            desc   = v.get("desc", "")
            tags   = extract_tags(desc)

            # Build TikTok page URL as fallback download target
            username   = author.get("uniqueId", "")
            page_url   = f"https://www.tiktok.com/@{username}/video/{vid_id}" if username else ""
            dl_addr    = vid.get("downloadAddr", "") or ""

            videos.append({
                "id":           vid_id,
                "author":       username,
                "displayName":  author.get("nickname", ""),
                "desc":         desc,
                "duration":     dur,
                "views":        stats.get("playCount", 0),
                "likes":        stats.get("diggCount", 0),
                "tags":         tags,
                "pageUrl":      page_url,
                "downloadAddr": dl_addr,
                "coverUrl":     vid.get("cover", "") or vid.get("originCover", "") or "",
                "keyword":      keyword,
                "keywordType":  keyword_type,
            })

            if len(videos) >= max_results:
                break

        cursor = response.get("cursor", 0)
        if not response.get("has_more", False):
            break

    return videos


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--keywords",         default="bhojpuri")
    parser.add_argument("--keyword-types",    default="")   # comma-separated: fixed,trending_today,trending_week,...
    parser.add_argument("--max-per-keyword",  type=int, default=30)
    parser.add_argument("--min-duration",     type=int, default=30)
    parser.add_argument("--max-duration",     type=int, default=90)
    parser.add_argument("--min-views",        type=int, default=100000)
    args = parser.parse_args()

    keywords = [k.strip() for k in args.keywords.split(",") if k.strip()]
    types    = [t.strip() for t in args.keyword_types.split(",") if t.strip()]
    # Pad types list to match keywords length; default to "fixed"
    kw_types = [(types[i] if i < len(types) else "fixed") for i in range(len(keywords))]

    from TikTokApi import TikTokApi

    seen: set[str] = set()

    async with TikTokApi() as api:
        await api.create_sessions(ms_tokens=[None], num_sessions=1, sleep_after=3)

        for kw, kt in zip(keywords, kw_types):
            videos = await search_keyword(api, kw, args.max_per_keyword, args.min_duration, args.max_duration, seen, kt, args.min_views)
            for v in videos:
                print(json.dumps(v, ensure_ascii=False), flush=True)
            print(f"[info] keyword={kw} type={kt} found={len(videos)}", file=sys.stderr)

if __name__ == "__main__":
    asyncio.run(main())
