import asyncio
import logging
import os
import socket
from collections.abc import Mapping
from pathlib import Path
from urllib.parse import quote, urlsplit

import httpx
from dotenv import dotenv_values

from app.core.config import Settings

logger = logging.getLogger(__name__)
REMOTE_SETTINGS = ("openai_model", "openai_timeout_seconds", "openai_max_output_tokens")


def _config_url(base_url: str, application: str, profile: str) -> str:
    return f"{base_url.rstrip('/')}/{quote(application, safe='')}/{quote(profile, safe='')}"


def fetch_config(settings: Settings) -> Mapping[str, object]:
    if not settings.config_server_uri:
        return {}

    profile = settings.spring_profiles_active.strip() or "dev"
    url = _config_url(settings.config_server_uri, settings.app_name, profile)
    response = httpx.get(url, timeout=httpx.Timeout(5.0, connect=2.0))
    response.raise_for_status()
    body = response.json()

    sources = body.get("propertySources") if isinstance(body, dict) else None
    if not isinstance(sources, list):
        raise ValueError("Config Server response is missing propertySources")

    merged: dict[str, object] = {}
    for source in sources:
        source_values = source.get("source", {}) if isinstance(source, dict) else {}
        if isinstance(source_values, dict):
            for key, value in source_values.items():
                name = key.strip().upper().replace(".", "_").replace("-", "_")
                merged.setdefault(name, value)
    return merged


def settings_with_config(settings: Settings) -> Settings:
    try:
        remote = fetch_config(settings)
        env_names = {name.upper() for name in os.environ}
        env_names.update(name.upper() for name in dotenv_values(Path(".env")))
        updates = {
            name: remote[name.upper()]
            for name in REMOTE_SETTINGS
            if name.upper() in remote and name.upper() not in env_names
        }
        if updates:
            return Settings.model_validate({**settings.model_dump(), **updates})
    except (httpx.HTTPError, ValueError):
        if settings.config_server_fail_fast:
            raise
        logger.warning("Config Server settings unavailable; using local settings")
    return settings


class EurekaClient:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.app_name = settings.app_name.upper()
        self.host_name = settings.eureka_instance_hostname or socket.gethostname()
        self.port = settings.server_port
        self.instance_id = f"{self.app_name.lower()}:{self.host_name}:{self.port}"
        self.task: asyncio.Task[None] | None = None
        self.registered = False

    def _resolve_ip(self) -> str:
        # Use the interface that can reach Eureka in Compose and ECS awsvpc mode.
        eureka = urlsplit(self.settings.eureka_uri)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as connection:
            connection.connect((eureka.hostname, eureka.port or 80))
            return connection.getsockname()[0]

    @property
    def _application_url(self) -> str:
        return f"{self.settings.eureka_uri.rstrip('/')}/apps/{quote(self.app_name, safe='')}"

    @property
    def _instance_url(self) -> str:
        return f"{self._application_url}/{quote(self.instance_id, safe='')}"

    def _instance_payload(self, ip_address: str) -> dict[str, object]:
        base_url = f"http://{ip_address}:{self.port}"
        return {
            "instance": {
                "instanceId": self.instance_id,
                "hostName": ip_address,
                "app": self.app_name,
                "ipAddr": ip_address,
                "status": "UP",
                "overriddenstatus": "UNKNOWN",
                "port": {"$": self.port, "@enabled": "true"},
                "securePort": {"$": 443, "@enabled": "false"},
                "vipAddress": self.app_name.lower(),
                "secureVipAddress": self.app_name.lower(),
                "homePageUrl": base_url,
                "statusPageUrl": f"{base_url}/actuator/health",
                "healthCheckUrl": f"{base_url}/actuator/health/readiness",
                "dataCenterInfo": {
                    "@class": "com.netflix.appinfo.InstanceInfo$DefaultDataCenterInfo",
                    "name": "MyOwn",
                },
                "leaseInfo": {
                    "renewalIntervalInSecs": self.settings.eureka_lease_renewal_seconds,
                    "durationInSecs": self.settings.eureka_lease_expiration_seconds,
                },
                "metadata": {"appVersion": self.settings.app_version},
            }
        }

    async def _register(self, client: httpx.AsyncClient) -> None:
        ip_address = self.settings.eureka_instance_ip or await asyncio.to_thread(self._resolve_ip)
        response = await client.post(self._application_url, json=self._instance_payload(ip_address))
        response.raise_for_status()
        self.registered = True

    async def _renew(self) -> None:
        interval = self.settings.eureka_lease_renewal_seconds
        async with httpx.AsyncClient(timeout=5.0) as client:
            while True:
                try:
                    if self.registered:
                        response = await client.put(self._instance_url)
                        if response.status_code == 404:
                            self.registered = False
                        else:
                            response.raise_for_status()
                    if not self.registered:
                        await self._register(client)
                except (httpx.HTTPError, OSError):
                    logger.warning("Eureka registration or renewal failed; retrying in %s seconds", interval)
                await asyncio.sleep(interval)

    def start(self) -> None:
        if self.settings.eureka_client_enabled:
            self.task = asyncio.create_task(self._renew())

    async def stop(self) -> None:
        if self.task is None:
            return
        self.task.cancel()
        await asyncio.gather(self.task, return_exceptions=True)
        async with httpx.AsyncClient(timeout=5.0) as client:
            try:
                response = await client.delete(self._instance_url)
                if response.status_code != 404:
                    response.raise_for_status()
            except httpx.HTTPError:
                logger.warning("Eureka deregistration failed; the lease will expire")
