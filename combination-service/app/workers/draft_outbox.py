"""Container entry point: python -m app.workers.draft_outbox --stream ... --event-type ..."""

import argparse
import logging
import time

from redis import Redis

from app.core.config import get_settings
from app.core.database import get_session_local
from app.services.job_outbox import publish_one

log = logging.getLogger(__name__)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--stream", required=True)
    parser.add_argument("--event-type", required=True)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    with Redis.from_url(
        get_settings().resolved_redis_url, socket_timeout=2, socket_connect_timeout=2
    ) as streams:
        while True:
            try:
                worked = publish_one(get_session_local(), streams, args.stream, args.event_type)
            except Exception:
                log.exception("DRAFT delivery failed; same eventId remains pending")
                if args.once:
                    raise
                worked = False
            if args.once:
                return
            if not worked:
                time.sleep(1)


if __name__ == "__main__":
    main()
