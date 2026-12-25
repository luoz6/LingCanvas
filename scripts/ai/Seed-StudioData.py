#!/usr/bin/env python3
"""
Convert 64 WebP style artworks to JPEG for Java ImageIO semantic studio generation,
upload 16 curated community artworks + thumbnails to MinIO (lingcanvas-private),
and idempotently seed ai_creation_db (community posts, likes, reference likes)
and ai_campaign_db (multi-phase flash sale campaigns).
"""

from __future__ import annotations

import datetime
import hashlib
import hmac
import io
import json
import pathlib
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from PIL import Image, ImageOps

ROOT = pathlib.Path(__file__).resolve().parents[2]
ENV_FILE = ROOT / "deploy" / "ai" / ".env"
PUBLIC_DIR = ROOT / "lingcanvas-web" / "public"
STYLES_WEBP_DIR = PUBLIC_DIR / "samples" / "styles"
STYLES_JPG_DIR = PUBLIC_DIR / "samples" / "styles-jpg"
MYSQL_CONTAINER = "lingcanvas-ai-v0-mysql-1"
MINIO_ENDPOINT = "http://127.0.0.1:19000"
MINIO_BUCKET = "lingcanvas-private"


def load_env(path: pathlib.Path) -> dict[str, str]:
    data: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        data[k.strip()] = v.strip()
    return data


def convert_styles_webp_to_jpg() -> int:
    STYLES_JPG_DIR.mkdir(parents=True, exist_ok=True)
    count = 0
    for src in sorted(STYLES_WEBP_DIR.glob("*.webp")):
        dst = STYLES_JPG_DIR / f"{src.stem}.jpg"
        if not dst.exists() or dst.stat().st_mtime < src.stat().st_mtime:
            try:
                with Image.open(src) as img:
                    rgb = img.convert("RGB")
                    rgb.save(dst, format="JPEG", quality=92, optimize=True)
            except OSError:
                # Fallback to ffmpeg when local Pillow lacks libwebp support
                subprocess.run(
                    ["ffmpeg", "-y", "-loglevel", "error", "-i", str(src), "-q:v", "2", str(dst)],
                    check=True,
                )
        count += 1
    return count


def sign_v4(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def s3_put_object(
    endpoint: str,
    access_key: str,
    secret_key: str,
    bucket: str,
    object_key: str,
    payload: bytes,
    content_type: str,
) -> None:
    parsed = urllib.parse.urlparse(endpoint)
    host = parsed.netloc
    region = "us-east-1"
    service = "s3"
    now = datetime.datetime.now(datetime.timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = now.strftime("%Y%m%d")

    encoded_key = urllib.parse.quote(object_key, safe="/")
    canonical_uri = f"/{bucket}/{encoded_key}"
    payload_hash = hashlib.sha256(payload).hexdigest()

    canonical_headers = (
        f"host:{host}\n"
        f"x-amz-content-sha256:{payload_hash}\n"
        f"x-amz-date:{amz_date}\n"
    )
    signed_headers = "host;x-amz-content-sha256;x-amz-date"
    canonical_request = "\n".join(
        [
            "PUT",
            canonical_uri,
            "",
            canonical_headers,
            signed_headers,
            payload_hash,
        ]
    )

    credential_scope = f"{date_stamp}/{region}/{service}/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            credential_scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )

    k_date = sign_v4(("AWS4" + secret_key).encode("utf-8"), date_stamp)
    k_region = sign_v4(k_date, region)
    k_service = sign_v4(k_region, service)
    k_signing = sign_v4(k_service, "aws4_request")
    signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    auth_header = (
        f"AWS4-HMAC-SHA256 Credential={access_key}/{credential_scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )

    url = f"{endpoint}{canonical_uri}"
    req = urllib.request.Request(url, data=payload, method="PUT")
    req.add_header("Host", host)
    req.add_header("Content-Type", content_type)
    req.add_header("x-amz-content-sha256", payload_hash)
    req.add_header("x-amz-date", amz_date)
    req.add_header("Authorization", auth_header)

    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            if resp.status not in (200, 201, 204):
                raise RuntimeError(f"Unexpected S3 PUT status {resp.status} for {object_key}")
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"S3 PUT failed ({err.code}) for {object_key}: {body}") from err


def render_png_and_thumb(src_path: pathlib.Path) -> tuple[bytes, bytes, bytes, bytes]:
    resample = getattr(Image, "Resampling", Image).LANCZOS
    with Image.open(src_path) as img:
        rgb = img.convert("RGB")
        full = ImageOps.fit(rgb, (768, 768), method=resample)
        png_buf = io.BytesIO()
        full.save(png_buf, format="PNG", optimize=True)
        png_bytes = png_buf.getvalue()

        thumb = ImageOps.fit(rgb, (480, 480), method=resample)
        jpg_buf = io.BytesIO()
        thumb.save(jpg_buf, format="JPEG", quality=88, optimize=True)
        jpg_bytes = jpg_buf.getvalue()

    return (
        png_bytes,
        hashlib.sha256(png_bytes).digest(),
        jpg_bytes,
        hashlib.sha256(jpg_bytes).digest(),
    )


def sql_escape(text: str) -> str:
    return (
        text.replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "")
    )


CURATED_POSTS = [
    {
        "idx": 1,
        "src": "samples/styles-jpg/porcelain.jpg",
        "title": "青花釉里白·釉光静物",
        "alias": "青瓷工坊",
        "category": "ILLUSTRATION",
        "tags": ["minimal", "ink", "editorial"],
        "likes": 128,
        "hours_ago": 3,
        "prompt": "青花瓷国风插画，素白胎骨上钴蓝缠枝莲纹细腻流转，冷调微光映出釉面玉润质感，极简留白构图，高定画册级细节",
    },
    {
        "idx": 2,
        "src": "samples/styles-jpg/cyber.jpg",
        "title": "雨夜赛博·虹光高架",
        "alias": "星野画室",
        "category": "ILLUSTRATION",
        "tags": ["contrast", "editorial", "poster"],
        "likes": 114,
        "hours_ago": 6,
        "prompt": "赛博都市雨夜全景，未来主义玻璃塔楼与湿润路面映出冷蓝霓虹倒影，低角度电影宽画幅光影，空气感细腻通透",
    },
    {
        "idx": 3,
        "src": "samples/styles-jpg/daylight.jpg",
        "title": "自然侧光·白瓷晨咖",
        "alias": "微光陈列室",
        "category": "PRODUCT",
        "tags": ["daylight", "studio", "minimal"],
        "likes": 134,
        "hours_ago": 3,
        "prompt": "哑光白瓷浓缩咖啡杯置于浅米色洞石台面，清晨窗边自然侧光投下柔和植物叶影，克制留白的高级商业静物棚拍",
    },
    {
        "idx": 4,
        "src": "samples/styles-jpg/mineral.jpg",
        "title": "千里青绿·云岚山脊",
        "alias": "墨韵研习社",
        "category": "ILLUSTRATION",
        "tags": ["watercolor", "ink", "minimal"],
        "likes": 89,
        "hours_ago": 14,
        "prompt": "传统青绿山水新绘，石青石绿矿彩层叠渲染远山云雾，细腻金线勾勒山脊走势，绢本雅致质感，冷逸空灵",
    },
    {
        "idx": 5,
        "src": "samples/styles-jpg/aurora.jpg",
        "title": "冰岛极光·镜湖之夜",
        "alias": "雾屿视觉",
        "category": "ILLUSTRATION",
        "tags": ["contrast", "minimal", "pastel"],
        "likes": 84,
        "hours_ago": 18,
        "prompt": "冷调冰原镜面湖泊倒映翡翠与钴蓝极光丝带，远处雪峰轮廓清晰宁静，清冽冷色调，长曝光摄影级通透质感",
    },
    {
        "idx": 6,
        "src": "samples/styles-jpg/gloss.jpg",
        "title": "立体行星·鎏金视觉",
        "alias": "浮光平面",
        "category": "PRODUCT",
        "tags": ["studio", "minimal", "contrast"],
        "likes": 96,
        "hours_ago": 11,
        "prompt": "温润磨砂金橙色带环行星悬浮在深蓝几何山脊上方，高级立体雕塑质感，精致渐变柔光，极简无文字视觉主图",
    },
    {
        "idx": 7,
        "src": "samples/styles-jpg/dunhuang.jpg",
        "title": "敦煌飞天·金箔乐舞",
        "alias": "青瓷工坊",
        "category": "ILLUSTRATION",
        "tags": ["gouache", "warm", "editorial"],
        "likes": 71,
        "hours_ago": 27,
        "prompt": "敦煌壁画风格飞天乐舞图，矿物质石青朱砂与古金箔晕染，飘带凌空舒展，岩彩肌理细腻古雅",
    },
    {
        "idx": 8,
        "src": "samples/styles-jpg/nordic.jpg",
        "title": "北欧静室·原木晨光",
        "alias": "浮光平面",
        "category": "PRODUCT",
        "tags": ["daylight", "minimal", "warm"],
        "likes": 65,
        "hours_ago": 31,
        "prompt": "北欧原木极简起居空间，浅橡木长桌与素色亚麻布艺，清晨冷白自然光斜洒落地窗，建筑杂志摄影构图",
    },
    {
        "idx": 9,
        "src": "samples/styles-jpg/watercolor.jpg",
        "title": "透明水彩·海雾灯塔",
        "alias": "林深绘梦",
        "category": "ILLUSTRATION",
        "tags": ["watercolor", "pastel", "minimal"],
        "likes": 58,
        "hours_ago": 36,
        "prompt": "透明水彩手绘海边孤岛灯塔，淡钴蓝与雾灰湿画法自然晕染，冷压水彩纸纹理清晰，轻盈静谧",
    },
    {
        "idx": 10,
        "src": "samples/styles-jpg/splash.jpg",
        "title": "气泡凝瞬·冷萃果饮",
        "alias": "光影构图师",
        "category": "PRODUCT",
        "tags": ["studio", "daylight", "contrast"],
        "likes": 53,
        "hours_ago": 42,
        "prompt": "高速商业静物摄影，冰块与透明气泡水花在玻璃杯周跃起定格，清冽逆光透射水晶质感，清爽极简背景",
    },
    {
        "idx": 11,
        "src": "samples/styles-jpg/holo.jpg",
        "title": "液态镭射·幻彩雕塑",
        "alias": "浮光平面",
        "category": "ILLUSTRATION",
        "tags": ["poster", "pastel", "editorial"],
        "likes": 49,
        "hours_ago": 48,
        "prompt": "三维玻璃与液态珠光镭射抽象雕塑，冷银与冰蓝折射柔和光谱，极简纯白画廊布景，未来设计感海报视觉",
    },
    {
        "idx": 12,
        "src": "samples/styles-jpg/editorial.jpg",
        "title": "杂志留白·器物光影",
        "alias": "光影构图师",
        "category": "PRODUCT",
        "tags": ["studio", "contrast", "editorial"],
        "likes": 62,
        "hours_ago": 38,
        "prompt": "极简器物静物杂志大片，干净石材台面与克制构图留白，柔光勾勒柔和轮廓，高端商业设计摄影",
    },
    {
        "idx": 13,
        "src": "samples/styles-jpg/galaxy.jpg",
        "title": "星河秘境·银穹微光",
        "alias": "星野画室",
        "category": "ILLUSTRATION",
        "tags": ["contrast", "pastel", "poster"],
        "likes": 38,
        "hours_ago": 59,
        "prompt": "璀璨星河横跨静谧雪山山谷，深邃午夜蓝天穹与微光星尘，浪漫叙事插画氛围，构图宏阔通透",
    },
    {
        "idx": 14,
        "src": "samples/styles-jpg/petstudio.jpg",
        "title": "棚拍萌宠·柔光肖像",
        "alias": "林深绘梦",
        "category": "ILLUSTRATION",
        "tags": ["studio", "warm", "minimal"],
        "likes": 31,
        "hours_ago": 64,
        "prompt": "极简棚拍萌宠写真，蓬松毛发在漫射柔光下根根分明，冷浅灰无缝背景衬托清澈眼神，干净克制",
    },
    {
        "idx": 15,
        "src": "samples/styles-jpg/wabi.jpg",
        "title": "微水泥茶席·侘寂留白",
        "alias": "墨韵研习社",
        "category": "PRODUCT",
        "tags": ["minimal", "daylight", "editorial"],
        "likes": 24,
        "hours_ago": 70,
        "prompt": "侘寂风微水泥茶室静物，手工粗陶茶器与枯枝剪影，静谧柔和漫射窗光，极简冷灰低饱和美学",
    },
    {
        "idx": 16,
        "src": "samples/styles-jpg/screenprint.jpg",
        "title": "复古丝印·几何展报",
        "alias": "浮光平面",
        "category": "ILLUSTRATION",
        "tags": ["poster", "collage", "editorial"],
        "likes": 17,
        "hours_ago": 76,
        "prompt": "瑞士国际主义复古丝网印刷展览海报，克制几何色块与精致半调网点纹理，冷蓝与炭黑套印，美术馆典藏风格",
    },
    {
        "idx": 17,
        "src": "samples/styles-jpg/sunny.jpg",
        "title": "晴空高山·孤帆镜湖",
        "alias": "星野画室",
        "category": "ILLUSTRATION",
        "tags": ["daylight", "pastel", "minimal"],
        "likes": 146,
        "hours_ago": 2,
        "prompt": "群山环抱的碧蓝高山湖泊上，一叶白色小帆船静静驶过，远处雪山与层叠白云在清澈晴空下倒映水面",
    },
    {
        "idx": 18,
        "src": "samples/styles-jpg/breeze.jpg",
        "title": "晴日海风·胶片人像",
        "alias": "林深绘梦",
        "category": "ILLUSTRATION",
        "tags": ["daylight", "editorial", "pastel"],
        "likes": 121,
        "hours_ago": 5,
        "prompt": "穿米白风衣的短发成年女性站在海边木栈道上，海风轻拂发丝，清透浅蓝日光人像写真，自然胶片质感",
    },
    {
        "idx": 19,
        "src": "samples/styles-jpg/clay.jpg",
        "title": "黏土手作·花田橘猫",
        "alias": "林深绘梦",
        "category": "ILLUSTRATION",
        "tags": ["warm", "pastel", "minimal"],
        "likes": 112,
        "hours_ago": 8,
        "prompt": "一只白胸小橘猫坐在开满雏菊的微缩花园中好奇望向镜头，手捏黏土微缩布景质感，柔和糖果色自然布光",
    },
    {
        "idx": 20,
        "src": "samples/styles-jpg/detective.jpg",
        "title": "侦探物语·英伦橘猫",
        "alias": "林深绘梦",
        "category": "ILLUSTRATION",
        "tags": ["warm", "editorial", "gouache"],
        "likes": 105,
        "hours_ago": 12,
        "prompt": "拟人化白胸橘猫小侦探，戴英伦格纹猎鹿帽与短斗篷，手持放大镜，温暖复古绘本细节质感",
    },
    {
        "idx": 21,
        "src": "samples/styles-jpg/wash.jpg",
        "title": "水墨写意·松间仙鹤",
        "alias": "墨韵研习社",
        "category": "ILLUSTRATION",
        "tags": ["ink", "watercolor", "minimal"],
        "likes": 109,
        "hours_ago": 15,
        "prompt": "传统宣纸水墨写意画，浓淡墨色勾勒远山近松，一只丹顶鹤优雅展翅掠过云雾溪谷，大幅空灵留白",
    },
    {
        "idx": 22,
        "src": "samples/styles-jpg/scifi.jpg",
        "title": "星际地平·科幻主图",
        "alias": "星野画室",
        "category": "PRODUCT",
        "tags": ["contrast", "poster", "editorial"],
        "likes": 101,
        "hours_ago": 19,
        "prompt": "巨大炽橙色带环行星从异星崎岖山脉地平线升起，电影级青橙对比体积光，史诗宽银幕视觉主图",
    },
    {
        "idx": 23,
        "src": "samples/styles-jpg/lacquer.jpg",
        "title": "黑金漆艺·金箔丹鹤",
        "alias": "青瓷工坊",
        "category": "ILLUSTRATION",
        "tags": ["contrast", "ink", "editorial"],
        "likes": 88,
        "hours_ago": 24,
        "prompt": "东方传统大漆黑金工艺画，深邃黑漆底色上以细腻描金与金箔肌理呈现展翅丹顶鹤与层叠山川",
    },
    {
        "idx": 24,
        "src": "samples/styles-jpg/dusk.jpg",
        "title": "落日熔金·暮光孤帆",
        "alias": "雾屿视觉",
        "category": "ILLUSTRATION",
        "tags": ["warm", "contrast", "minimal"],
        "likes": 83,
        "hours_ago": 29,
        "prompt": "橙金色斜阳洒在静谧高山湖面，一叶白帆划开闪烁的金色波光，远山剪影柔和渐隐",
    },
]

REFERENCE_LIKE_COUNTS = {
    "starlight": 94,
    "kyoto": 88,
    "amber": 82,
    "audio": 79,
    "mirror": 73,
    "boat": 68,
    "neon": 64,
    "latte": 59,
    "facets": 55,
    "fox": 51,
    "tabby": 47,
    "time": 43,
    "midnight": 39,
    "refuge": 36,
    "bouquet": 31,
    "canyon": 27,
    "instant": 23,
    "sneaker": 19,
    "portal": 16,
    "westminster": 12,
}


def run_mysql(password: str, sql: str) -> None:
    cmd = [
        "docker",
        "exec",
        "-i",
        "-e",
        f"MYSQL_PWD={password}",
        MYSQL_CONTAINER,
        "mysql",
        "-uroot",
        "--default-character-set=utf8mb4",
    ]
    res = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True)
    if res.returncode != 0:
        err = res.stderr.decode("utf-8", errors="replace")
        raise RuntimeError(f"MySQL seed failed:\n{err}")


def main() -> int:
    env = load_env(ENV_FILE)
    db_pw = env["AI_DB_PASSWORD"]
    access_key = env["AI_OBJECT_ACCESS_KEY"]
    secret_key = env["AI_OBJECT_SECRET_KEY"]

    converted = convert_styles_webp_to_jpg()
    print(f"[1/4] Converted/verified {converted} style artworks in samples/styles-jpg/")

    now = datetime.datetime.now(datetime.timezone.utc)
    sql_lines: list[str] = ["SET NAMES utf8mb4;", "USE ai_creation_db;"]

    for item in CURATED_POSTS:
        idx = item["idx"]
        src_path = PUBLIC_DIR / item["src"]
        if not src_path.is_file():
            raise FileNotFoundError(f"Missing seed artwork: {src_path}")

        png_bytes, png_digest, jpg_bytes, jpg_digest = render_png_and_thumb(src_path)

        task_id = 920000000000 + idx
        attempt_id = 921000000000 + idx
        asset_id = 922000000000 + idx
        post_id = 923000000000 + idx
        owner_id = 910000000000 + ((idx - 1) % 8) + 1

        asset_key = f"seed/v1/asset-{asset_id}.png"
        thumb_key = f"seed/v1/thumb-{asset_id}.jpg"
        share_token = str(uuid.uuid5(uuid.NAMESPACE_DNS, f"lingcanvas.seed.asset.{asset_id}"))

        s3_put_object(MINIO_ENDPOINT, access_key, secret_key, MINIO_BUCKET, asset_key, png_bytes, "image/png")
        s3_put_object(MINIO_ENDPOINT, access_key, secret_key, MINIO_BUCKET, thumb_key, jpg_bytes, "image/jpeg")

        pub_dt = (now - datetime.timedelta(hours=item["hours_ago"])).strftime("%Y-%m-%d %H:%M:%S.000")
        params_json = json.dumps({"prompt": item["prompt"], "width": 768, "height": 768}, ensure_ascii=False)
        recipe_json = json.dumps(
            {"prompt": item["prompt"], "modelId": "301", "width": 768, "height": 768},
            ensure_ascii=False,
        )
        payload_hash_hex = hashlib.sha256(f"seed-task-{task_id}".encode("utf-8")).hexdigest()

        sql_lines.append(
            f"""
INSERT INTO creation_task(
  task_id, user_id, request_id, payload_hash, model_id, pricing_version, params,
  cost_credits, status, current_attempt_id, created_at, updated_at, terminal_at
) VALUES (
  {task_id}, {owner_id}, 'SEED-TASK-{idx:02d}', UNHEX('{payload_hash_hex}'), 301, 1,
  '{sql_escape(params_json)}', 10, 'SUCCEEDED', {attempt_id}, '{pub_dt}', '{pub_dt}', '{pub_dt}'
) ON DUPLICATE KEY UPDATE params=VALUES(params), status='SUCCEEDED';
"""
        )
        sql_lines.append(
            f"""
INSERT INTO task_attempt(attempt_id, task_id, attempt_no, provider_id, status, created_at, updated_at)
VALUES ({attempt_id}, {task_id}, 1, 401, 'SUCCEEDED', '{pub_dt}', '{pub_dt}')
ON DUPLICATE KEY UPDATE status='SUCCEEDED';
"""
        )
        sql_lines.append(
            f"""
INSERT INTO asset(
  asset_id, task_id, attempt_id, owner_id, image_index, object_key, digest,
  visibility, audit_status, share_version, share_token, submitted_at, reviewed_at, reviewed_by, created_at
) VALUES (
  {asset_id}, {task_id}, {attempt_id}, {owner_id}, 0, '{asset_key}', UNHEX('{png_digest.hex()}'),
  'PUBLIC', 'APPROVED', 1, '{share_token}', '{pub_dt}', '{pub_dt}', 'studio-curator', '{pub_dt}'
) ON DUPLICATE KEY UPDATE
  object_key=VALUES(object_key), digest=VALUES(digest),
  visibility='PUBLIC', audit_status='APPROVED', share_version=1, share_token=VALUES(share_token);
"""
        )
        sql_lines.append(
            f"""
INSERT INTO asset_thumbnail(asset_id, digest, object_key, status, attempts)
VALUES ({asset_id}, UNHEX('{jpg_digest.hex()}'), '{thumb_key}', 'READY', 1)
ON DUPLICATE KEY UPDATE digest=VALUES(digest), object_key=VALUES(object_key), status='READY';
"""
        )
        sql_lines.append(
            f"""
INSERT INTO community_post(
  post_id, asset_id, author_id, revision, share_version, title, category, alias,
  status, allow_remix, recipe_json, submitted_at, published_at, author_listed
) VALUES (
  {post_id}, {asset_id}, {owner_id}, 1, 1, '{sql_escape(item["title"])}', '{item["category"]}',
  '{sql_escape(item["alias"])}', 'LIVE', 1, '{sql_escape(recipe_json)}', '{pub_dt}', '{pub_dt}', 1
) ON DUPLICATE KEY UPDATE
  revision=revision+1, title=VALUES(title), category=VALUES(category), alias=VALUES(alias),
  status='LIVE', allow_remix=1, recipe_json=VALUES(recipe_json),
  published_at=VALUES(published_at), author_listed=1, share_version=1;
"""
        )
        sql_lines.append(f"DELETE FROM post_tag WHERE post_id={post_id};")
        for tag in item["tags"]:
            sql_lines.append(f"INSERT INTO post_tag(post_id, tag) VALUES ({post_id}, '{tag}');")

        # Seed realistic likes (preserve any real user likes with user_id < 930000000000)
        sql_lines.append(f"DELETE FROM post_like WHERE post_id={post_id} AND user_id >= 930000000000;")
        like_values = ", ".join(
            f"({post_id}, {930000000000 + u}, '{pub_dt}')" for u in range(1, item["likes"] + 1)
        )
        sql_lines.append(f"INSERT IGNORE INTO post_like(post_id, user_id, created_at) VALUES {like_values};")

    print(f"[2/4] Uploaded {len(CURATED_POSTS)} PNG artworks + JPEG thumbnails to MinIO ({MINIO_BUCKET})")

    # Seed reference_like counts for inspiration gallery ranking
    for ref_id, count in REFERENCE_LIKE_COUNTS.items():
        ref_vals = ", ".join(f"('{ref_id}', {940000000000 + u})" for u in range(1, count + 1))
        sql_lines.append(f"INSERT IGNORE INTO reference_like(reference_id, user_id) VALUES {ref_vals};")

    # Seed multi-phase Flash Sale campaigns in ai_campaign_db
    sql_lines.append("USE ai_campaign_db;")
    active_start = (now - datetime.timedelta(minutes=30)).strftime("%Y-%m-%d %H:%M:%S.000")
    active_end = (now + datetime.timedelta(hours=24)).strftime("%Y-%m-%d %H:%M:%S.000")
    upcoming_start = (now + datetime.timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S.000")
    upcoming_end = (now + datetime.timedelta(hours=26)).strftime("%Y-%m-%d %H:%M:%S.000")

    # Active Studio 900-credit Flash Offer (¥49.90 vs ¥69.90)
    sql_lines.append(
        f"""
INSERT IGNORE INTO campaign(
  campaign_id, package_id, package_version, start_at, end_at, status, price_fen, total, available, initial_mode
) VALUES (
  810000740340, 203, 1, '{active_start}', '{active_end}', 'ACTIVE', 4990, 30, 30, 'REDIS_MQ'
);
"""
    )
    # Upcoming Pro 350-credit Flash Offer in 2h (¥18.90 vs ¥29.90)
    sql_lines.append(
        f"""
INSERT IGNORE INTO campaign(
  campaign_id, package_id, package_version, start_at, end_at, status, price_fen, total, available, initial_mode
) VALUES (
  810000740341, 202, 1, '{upcoming_start}', '{upcoming_end}', 'ACTIVE', 1890, 60, 60, 'REDIS_MQ'
);
"""
    )

    run_mysql(db_pw, "\n".join(sql_lines))
    print(f"[3/4] Seeded {len(CURATED_POSTS)} live community works, 20 ranked inspiration items, and multi-phase flash campaigns in MySQL")
    print("[4/4] Done!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
