"""Load reviewed card images (approved-originals.zip): files to S3, rows to ai_card_image.

The two steps can run in different places, because only the AWS network reaches the database:
  --upload        put the files in S3 (needs S3_IMAGE_BUCKET, S3_IMAGE_PREFIX and AWS credentials)
  --sql FILE      write the rows as SQL that is safe to run again
Without them only the numbers are printed.
"""

import argparse
import hashlib
import json
import os
import re
import sys
import zipfile
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from time import time

sys.path.insert(0, str(Path(__file__).parents[1]))

from app.services.card_images import DEFAULT, extension, place_of

NOT_A_THEME = {"PORTION_REVIEW"}  # a review round, not a look


def rows_of(archive, prefix):
    """(row, file name in the zip) of every approved image, checked against its checksum."""
    names = {Path(name).stem: name for name in archive.namelist() if name.startswith("images/")}
    for image in json.loads(archive.read("manifest.json"))["images"]:
        if image["decision"] != "O":
            raise ValueError(f"{image['id']} is not approved")
        if not re.fullmatch(r"[0-9a-f]{20}", image["id"]):
            raise ValueError("Unexpected image id")
        name = names[image["id"]]
        if hashlib.sha256(archive.read(name)).hexdigest() != image["sha256"]:
            raise ValueError(f"{image['id']} does not match its checksum")
        theme = DEFAULT if image["variant"] in NOT_A_THEME else image["variant"]
        suffix, _ = extension(archive.read(name))
        yield {
            "id": image["id"], "recipe_id": image["recipeId"],
            "scene": place_of(image["scene"], theme), "theme": theme,
            "s3_key": f"{prefix.rstrip('/')}/approved/{image['id']}{suffix}",
            "status": "APPROVED", "provider": image["provider"][:40], "prompt": image["prompt"],
            "created_at": time(),
        }, name


def quoted(value):
    return str(value) if isinstance(value, float) else "'" + value.replace("'", "''") + "'"


def sql(rows):
    lines = ["BEGIN;"]
    for row in rows:
        lines.append(
            f"INSERT INTO combination.ai_card_image ({', '.join(row)}) "
            f"VALUES ({', '.join(map(quoted, row.values()))}) ON CONFLICT DO NOTHING;"
        )
    return "\n".join([*lines, "COMMIT;", ""])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--prefix", default=os.environ.get("S3_IMAGE_PREFIX", "images/combination/dev/"))
    parser.add_argument("--upload", action="store_true")
    parser.add_argument("--sql", type=Path)
    args = parser.parse_args()
    with zipfile.ZipFile(args.archive) as archive:
        found = list(rows_of(archive, args.prefix))
        print(f"approved images: {len(found)}")
        print("different dish, scene and theme:",
              len({(r["recipe_id"], r["scene"], r["theme"]) for r, _ in found}))
        print("scenes:", dict(Counter(r["scene"] for r, _ in found)))
        if args.sql:
            args.sql.write_text(sql([row for row, _ in found]), encoding="utf-8", newline="\n")
            print(f"wrote {args.sql}")
        if args.upload:
            from app.core.config import get_settings
            from app.services.card_images import CardImages

            images = CardImages(get_settings())
            if not images.settings.s3_image_bucket:
                parser.error("S3_IMAGE_BUCKET is not set")
            files = [(row["s3_key"], archive.read(name)) for row, name in found]
            images.put(*files[0], extension(files[0][1])[1])  # Fail once, not 264 times.
            with ThreadPoolExecutor(8) as pool:
                list(pool.map(lambda f: images.put(*f, extension(f[1])[1]), files[1:]))
            print(f"uploaded {len(files)}")


if __name__ == "__main__":
    main()
