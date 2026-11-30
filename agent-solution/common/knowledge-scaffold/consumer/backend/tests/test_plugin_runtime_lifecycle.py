# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Application lifecycle of runtime plugins, exercised with a synthetic plugin."""

from __future__ import annotations

import threading
from types import SimpleNamespace

import app as app_module
import pytest
from backend_synthetic_credentials import ADMIN_API_TOKEN
from fastapi import APIRouter
from fastapi.testclient import TestClient
from internal_access import internal
from plugin_api.extensions import PluginRegistry, install_plugin_registry
from starlette.routing import NoMatchFound

_PLUGIN_ID = "synthetic"
_SERVICE_KEY = "SYNTHETIC_PLUGIN_SERVICE"
_ROUTE_PATH = "/api/synthetic-plugin/ping"
_ROUTE_NAME = "synthetic_plugin_ping"


class _SyntheticWorker:
    def __init__(self, service, *, fail_start_for=None):
        self.service = service
        self.running = False
        self.stop_calls = 0
        self._fail_start_for = fail_start_for

    def start(self):
        if self._fail_start_for is not None and self.service is self._fail_start_for:
            raise RuntimeError("synthetic worker start failure")
        self.running = True
        return self

    def stop(self, *, timeout_seconds=5.0):
        del timeout_seconds
        self.running = False
        self.stop_calls += 1
        return True


class _SyntheticPlugin:
    plugin_id = _PLUGIN_ID
    service_key = _SERVICE_KEY

    def __init__(self):
        self.bound = []
        self.workers = []
        self.worker_factory = _SyntheticWorker
        self.router = APIRouter()
        self.router.add_api_route(_ROUTE_PATH, _ping, methods=["GET"], name=_ROUTE_NAME)

    @staticmethod
    def tool_providers():
        return ()

    @staticmethod
    def package_extensions():
        return ()

    def routers(self):
        return (self.router,)

    @staticmethod
    def build_services(*, runtime_root):
        del runtime_root
        return None

    def bind_services(self, services):
        self.bound.append(services)

    def create_worker(self, services):
        worker = self.worker_factory(services)
        self.workers.append(worker)
        return worker


async def _ping():
    return {"status": "ok"}


@pytest.fixture
def plugin():
    synthetic = _SyntheticPlugin()
    previous = install_plugin_registry(PluginRegistry([synthetic]))
    try:
        yield synthetic
    finally:
        install_plugin_registry(previous)


@pytest.fixture
def no_plugins():
    previous = install_plugin_registry(PluginRegistry())
    try:
        yield
    finally:
        install_plugin_registry(previous)


def _runtime_bundle(plugin_service=None):
    return {
        "auth_manager": object(),
        "user_store_manager": object(),
        "llm_router": object(),
        "config": object(),
        "agent_config": object(),
        "plugin_services": {_PLUGIN_ID: plugin_service},
    }


def _stub_lifespan(monkeypatch, runtime):
    class FakeRuntimeContainer:
        def __init__(self, *, config, components_factory):
            self.config = config
            self.components_factory = components_factory

        async def start(self):
            return None

        async def close(self, *, deadline):
            return True

    async def stop_runtime_warmup(*, deadline):
        return True

    monkeypatch.setattr(
        app_module,
        "recover_workspace_ontology_replacements",
        lambda _root: None,
    )
    monkeypatch.setattr(app_module, "build_runtime_services", lambda **kwargs: runtime)
    monkeypatch.setattr(
        app_module,
        "initialize_runtime_dependencies",
        lambda *args, **kwargs: SimpleNamespace(
            operation_patcher=None,
            reflection_worker=None,
        ),
    )
    monkeypatch.setattr(app_module, "RuntimeContainer", FakeRuntimeContainer)
    monkeypatch.setattr(
        app_module.NativeAsyncRuntimeConfig,
        "from_agent_config",
        lambda _config: SimpleNamespace(shutdown_total_deadline_seconds=30.0),
    )
    monkeypatch.setattr(app_module, "components_factory", lambda _provider: object())
    monkeypatch.setattr(app_module, "set_agent_execution_runtime", lambda _runtime: None)
    monkeypatch.setattr(app_module, "start_runtime_warmup", lambda **kwargs: None)
    monkeypatch.setattr(app_module, "stop_runtime_warmup", stop_runtime_warmup)
    monkeypatch.setattr(app_module, "init_skill_evolution_worker", lambda: None)
    monkeypatch.setattr(app_module, "reset_skill_evolution_singletons", lambda: None)
    monkeypatch.setattr(app_module, "start_observability", lambda: None)
    monkeypatch.setattr(app_module, "shutdown_observability", lambda **kwargs: None)


def test_refresh_preserves_active_session_store_instances_and_terminal(
    monkeypatch,
    tmp_path,
    plugin,
):
    from workspace.user_store_manager import UserStoreManager

    workspace_runtime = tmp_path / "workspace-users"
    workspace_runtime.mkdir()
    monkeypatch.setattr(
        "workspace.user_store_manager.get_workspace_paths",
        lambda _workspace_id: SimpleNamespace(
            users_runtime_dir=workspace_runtime,
        ),
    )
    manager = UserStoreManager(
        str(tmp_path / "chats"),
        str(tmp_path / "executions"),
    )
    chat_store = manager.get_chat_store("user-refresh", "workspace-refresh")
    execution_store = manager.get_execution_store(
        "user-refresh",
        "workspace-refresh",
    )
    execution_store.start_turn(
        "session-refresh",
        1,
        "run-refresh",
        "Synthetic active request",
    )
    config = SimpleNamespace(
        auth_server_url="https://auth.example.net",
        auth_server_admin_token=ADMIN_API_TOKEN,
        auth_server_audience="synthetic-audience",
        auth_server_issuer="https://auth.example.net",
        chat_storage_dir=tmp_path / "new-chat",
        execution_storage_dir=tmp_path / "new-execution",
        project_root=tmp_path,
    )
    agent_config = SimpleNamespace(limits=object())
    application = SimpleNamespace(
        state=SimpleNamespace(
            services={
                "LLM_ROUTER": object(),
                "USER_STORE_MANAGER": manager,
            },
            runtime_container=None,
            plugin_workers={},
        )
    )
    dependency_managers = []
    monkeypatch.setattr(app_module.AppConfig, "from_env", lambda: config)
    monkeypatch.setattr(
        app_module.AgentConfig,
        "from_env",
        lambda: agent_config,
    )
    monkeypatch.setattr(
        app_module,
        "LLMRouter",
        lambda *args, **kwargs: object(),
    )
    monkeypatch.setattr(app_module, "configure_llm_router", lambda _router: None)
    monkeypatch.setattr(
        app_module,
        "RemoteAuthBackend",
        lambda **_kwargs: object(),
    )
    monkeypatch.setattr(
        app_module.ToolOutputLimits,
        "from_config",
        lambda _limits: None,
    )
    monkeypatch.setattr(
        app_module,
        "update_runtime_dependencies",
        lambda store_manager, **_kwargs: dependency_managers.append(store_manager),
    )

    refreshed = app_module.refresh_runtime_services(application)
    current_manager = application.state.services["USER_STORE_MANAGER"]
    current_chat_store = current_manager.get_chat_store(
        "user-refresh",
        "workspace-refresh",
    )
    current_execution_store = current_manager.get_execution_store(
        "user-refresh",
        "workspace-refresh",
    )
    current_execution_store.complete_turn(
        "session-refresh",
        1,
        {"answer": "completed after refresh"},
        "completed",
        run_id="run-refresh",
    )
    completed_turn = current_execution_store.get_turn(
        "session-refresh",
        1,
    )

    assert refreshed["user_store_manager"] is manager
    assert refreshed["plugin_services"] == {_PLUGIN_ID: None}
    assert current_manager is manager
    assert current_chat_store is chat_store
    assert current_execution_store is execution_store
    assert dependency_managers == [manager]
    assert completed_turn["status"] == "success"
    assert completed_turn["final_output"] == {"answer": "completed after refresh"}


def test_shutdown_stops_worker_installed_after_startup(monkeypatch, plugin):
    _stub_lifespan(monkeypatch, _runtime_bundle())
    application = app_module.create_app()

    with TestClient(application):
        assert application.state.plugin_workers == {}
        worker = internal(app_module).install_plugin_worker(
            application,
            plugin,
            object(),
        )
        assert worker.running is True

    assert plugin.workers[-1].running is False
    assert application.state.plugin_workers == {}


def test_shutdown_accepts_worker_removed_after_startup(monkeypatch, plugin):
    _stub_lifespan(monkeypatch, _runtime_bundle(object()))
    application = app_module.create_app()

    with TestClient(application):
        worker = application.state.plugin_workers[_PLUGIN_ID]
        assert worker.running is True
        assert (
            internal(app_module).install_plugin_worker(
                application,
                plugin,
                None,
            )
            is None
        )
        assert worker.running is False

    assert application.state.plugin_workers == {}


def test_install_refuses_to_replace_unterminated_worker(plugin):
    class BlockedWorker:
        running = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def stop(self, *, timeout_seconds=5.0):
            del timeout_seconds
            return False

    previous = BlockedWorker()
    application = SimpleNamespace(state=SimpleNamespace(plugin_workers={_PLUGIN_ID: previous}))

    with pytest.raises(RuntimeError, match="did not stop before replacement"):
        internal(app_module).install_plugin_worker(
            application,
            plugin,
            object(),
        )

    assert application.state.plugin_workers[_PLUGIN_ID] is previous
    assert plugin.workers == []


def test_shutdown_retains_ownership_of_unterminated_worker():
    class BlockedWorker:
        running = True

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def stop(self, *, timeout_seconds):
            assert timeout_seconds == 0.01
            return False

    worker = BlockedWorker()
    application = SimpleNamespace(state=SimpleNamespace(plugin_workers={_PLUGIN_ID: worker}))

    with pytest.raises(RuntimeError, match="did not stop during shutdown: synthetic"):
        internal(app_module).stop_plugin_workers(
            application,
            timeout_seconds=0.01,
        )

    assert application.state.plugin_workers[_PLUGIN_ID] is worker


def test_concurrent_worker_refresh_keeps_only_latest_worker_running(plugin):
    application = SimpleNamespace(state=SimpleNamespace(plugin_workers={}))
    first_start_entered = threading.Event()
    release_first_start = threading.Event()
    second_start_entered = threading.Event()

    class GatedWorker(_SyntheticWorker):
        def start(self):
            self.running = True
            if self.service == "service-first":
                first_start_entered.set()
                release_first_start.wait(timeout=1)
            elif self.service == "service-second":
                second_start_entered.set()
            return self

    plugin.worker_factory = GatedWorker
    old_worker = plugin.create_worker("service-old").start()
    application.state.plugin_workers[_PLUGIN_ID] = old_worker
    first_refresh = threading.Thread(
        target=internal(app_module).install_plugin_worker,
        args=(application, plugin, "service-first"),
    )
    second_refresh = threading.Thread(
        target=internal(app_module).install_plugin_worker,
        args=(application, plugin, "service-second"),
    )
    first_refresh.start()
    assert first_start_entered.wait(timeout=1)
    second_refresh.start()
    second_start_entered.wait(timeout=0.2)
    release_first_start.set()
    first_refresh.join(timeout=1)
    second_refresh.join(timeout=1)

    assert not first_refresh.is_alive()
    assert not second_refresh.is_alive()
    current_worker = application.state.plugin_workers[_PLUGIN_ID]
    assert current_worker.service == "service-second"
    assert [worker for worker in plugin.workers if worker.running] == [current_worker]
    assert all(worker.stop_calls == 1 for worker in plugin.workers if worker is not current_worker)


def _refresh_application(old_services, old_worker):
    return SimpleNamespace(
        state=SimpleNamespace(
            services=old_services,
            runtime_container=None,
            plugin_workers={_PLUGIN_ID: old_worker},
        )
    )


def test_refresh_rolls_back_services_when_worker_start_fails(monkeypatch, plugin):
    manager = object()
    old_plugin_service = object()
    new_plugin_service = object()
    old_services = {
        "LLM_ROUTER": object(),
        "USER_STORE_MANAGER": manager,
        "AGENT_CONFIG": object(),
        "PLUGIN_SERVICES": {_PLUGIN_ID: old_plugin_service},
        _SERVICE_KEY: old_plugin_service,
    }
    refreshed = _runtime_bundle(new_plugin_service)
    refreshed["user_store_manager"] = manager

    def worker_factory(service):
        return _SyntheticWorker(service, fail_start_for=new_plugin_service)

    plugin.worker_factory = worker_factory
    old_worker = plugin.create_worker(old_plugin_service).start()
    application = _refresh_application(old_services, old_worker)
    monkeypatch.setattr(app_module, "build_runtime_services", lambda **_kwargs: refreshed)
    monkeypatch.setattr(app_module, "configure_llm_router", lambda _router: None)
    monkeypatch.setattr(
        app_module,
        "update_runtime_dependencies",
        lambda *_args, **_kwargs: SimpleNamespace(),
    )

    with pytest.raises(RuntimeError, match="synthetic worker start failure"):
        app_module.refresh_runtime_services(application)

    current_worker = application.state.plugin_workers[_PLUGIN_ID]
    assert application.state.services is old_services
    assert current_worker.service is old_plugin_service
    assert current_worker.running is True
    assert plugin.bound == [new_plugin_service, old_plugin_service]
    assert all(not worker.running for worker in plugin.workers if worker is not current_worker)


def test_refresh_rolls_back_worker_when_runtime_update_fails(monkeypatch, plugin):
    manager = object()
    old_plugin_service = object()
    new_plugin_service = object()
    old_agent_config = object()
    new_agent_config = object()
    old_services = {
        "LLM_ROUTER": object(),
        "USER_STORE_MANAGER": manager,
        "AGENT_CONFIG": old_agent_config,
        "PLUGIN_SERVICES": {_PLUGIN_ID: old_plugin_service},
        _SERVICE_KEY: old_plugin_service,
    }
    refreshed = _runtime_bundle(new_plugin_service)
    refreshed["user_store_manager"] = manager
    refreshed["agent_config"] = new_agent_config
    old_worker = plugin.create_worker(old_plugin_service).start()
    application = _refresh_application(old_services, old_worker)
    dependency_configs = []

    def update_runtime(_manager, *, agent_config):
        dependency_configs.append(agent_config)
        if agent_config is new_agent_config:
            raise RuntimeError("synthetic runtime update failure")
        return SimpleNamespace()

    monkeypatch.setattr(app_module, "build_runtime_services", lambda **_kwargs: refreshed)
    monkeypatch.setattr(app_module, "configure_llm_router", lambda _router: None)
    monkeypatch.setattr(app_module, "update_runtime_dependencies", update_runtime)

    with pytest.raises(RuntimeError, match="synthetic runtime update failure"):
        app_module.refresh_runtime_services(application)

    current_worker = application.state.plugin_workers[_PLUGIN_ID]
    assert application.state.services is old_services
    assert current_worker is old_worker
    assert current_worker.running is True
    assert dependency_configs == [new_agent_config, old_agent_config]
    assert plugin.bound == [new_plugin_service, old_plugin_service]
    assert all(not worker.running for worker in plugin.workers if worker is not current_worker)


def test_create_app_exposes_plugin_service_under_declared_key(monkeypatch, plugin):
    expected_service = object()
    _stub_lifespan(monkeypatch, _runtime_bundle(expected_service))
    monkeypatch.setattr(plugin, "create_worker", lambda _services: None)

    application = app_module.create_app()

    with TestClient(application):
        assert application.state.services[_SERVICE_KEY] is expected_service
        assert application.state.services["PLUGIN_SERVICES"] == {_PLUGIN_ID: expected_service}
        assert plugin.bound == [expected_service]

    assert application.state.services == {}
    assert plugin.bound == [expected_service, None]


def test_refresh_replaces_plugin_service_only_after_success(monkeypatch, plugin):
    old_service = object()
    new_service = object()
    application = SimpleNamespace(
        state=SimpleNamespace(
            services={
                "LLM_ROUTER": object(),
                "PLUGIN_SERVICES": {_PLUGIN_ID: old_service},
                _SERVICE_KEY: old_service,
            },
            runtime_container=None,
            plugin_workers={},
        )
    )
    monkeypatch.setattr(
        app_module,
        "build_runtime_services",
        lambda **kwargs: _runtime_bundle(new_service),
    )
    monkeypatch.setattr(app_module, "update_runtime_dependencies", lambda *args, **kwargs: None)
    monkeypatch.setattr(plugin, "create_worker", lambda _services: None)

    app_module.refresh_runtime_services(application)
    assert application.state.services[_SERVICE_KEY] is new_service

    def failing_build(**_kwargs):
        raise RuntimeError("synthetic build failure")

    monkeypatch.setattr(app_module, "build_runtime_services", failing_build)
    with pytest.raises(RuntimeError, match="synthetic build failure"):
        app_module.refresh_runtime_services(application)

    assert application.state.services[_SERVICE_KEY] is new_service


def _has_plugin_route(application):
    # Newer FastAPI keeps included routers lazy, so resolve by endpoint name.
    try:
        return application.url_path_for(_ROUTE_NAME) == _ROUTE_PATH
    except NoMatchFound:
        return False


@pytest.mark.usefixtures("plugin")
def test_enabled_plugin_routers_are_registered():
    assert _has_plugin_route(app_module.create_app())


@pytest.mark.usefixtures("no_plugins")
def test_without_plugins_no_plugin_route_service_or_worker_exists(monkeypatch):
    runtime = _runtime_bundle()
    runtime["plugin_services"] = {}
    _stub_lifespan(monkeypatch, runtime)
    application = app_module.create_app()

    assert not _has_plugin_route(application)
    with TestClient(application):
        assert application.state.services["PLUGIN_SERVICES"] == {}
        assert _SERVICE_KEY not in application.state.services
        assert application.state.plugin_workers == {}
