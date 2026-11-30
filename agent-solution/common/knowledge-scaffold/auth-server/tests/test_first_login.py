# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Persistent first-login state, migration and failed-write regression tests."""
import json
from concurrent.futures import ThreadPoolExecutor

import pytest

from auth_server.users import UserStore
from auth_server.policy import PasswordPolicyError
from auth_server_synthetic_credentials import (
    BOOTSTRAP_ADMIN_PASSWORD, STRONG_PASSWORD, NEW_STRONG_PASSWORD, INVALID_PASSWORD,
)


@pytest.fixture()
def store(tmp_path):
    return UserStore(tmp_path / "users.json", bootstrap_admin_password=BOOTSTRAP_ADMIN_PASSWORD)


def test_bootstrap_state_survives_login_and_restart(store):
    assert store.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD).password_change_required
    restarted = UserStore(store.users_file)
    assert restarted.get_user("admin").password_change_required
    assert restarted.list_users_admin()[0]["password_change_required"] is True
    restarted.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, STRONG_PASSWORD)
    assert UserStore(store.users_file).authenticate("admin", STRONG_PASSWORD).password_change_required is False
    assert restarted.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD) is None


@pytest.mark.parametrize("new_password", [INVALID_PASSWORD, BOOTSTRAP_ADMIN_PASSWORD])
def test_policy_failure_keeps_initial_password_and_state(store, new_password):
    with pytest.raises(PasswordPolicyError):
        store.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, new_password)
    assert store.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD).password_change_required
    assert UserStore(store.users_file).get_user("admin").password_change_required


def test_failed_atomic_replace_cannot_unlock_cached_or_restarted_user(store, monkeypatch):
    import auth_server.users as users_module

    before = store.get_user("admin")
    original_replace = users_module.os.replace

    def fail_replace(*_args):
        raise OSError("synthetic write failure")

    monkeypatch.setattr(users_module.os, "replace", fail_replace)
    with pytest.raises(OSError, match="synthetic write failure"):
        store.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, STRONG_PASSWORD)
    assert store.get_user("admin") == before
    assert UserStore(store.users_file).get_user("admin") == before
    assert store.authenticate("admin", BOOTSTRAP_ADMIN_PASSWORD).password_change_required
    assert store.authenticate("admin", STRONG_PASSWORD) is None
    monkeypatch.setattr(users_module.os, "replace", original_replace)
    assert store.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, STRONG_PASSWORD).token_version == 2


@pytest.mark.parametrize("flag", [True, False, None])
def test_migration_preserves_explicit_state_without_guessing_password_source(tmp_path, flag):
    record = {"username": "legacy", "role": "user", "password": STRONG_PASSWORD}
    if flag is not None:
        record["must_change_password"] = flag
    users_file = tmp_path / "users.json"
    users_file.write_text(json.dumps({"users": [record]}), encoding="utf-8")
    store = UserStore(users_file)
    assert store.authenticate("legacy", STRONG_PASSWORD).password_change_required is (flag is True)
    saved = json.loads(users_file.read_text(encoding="utf-8"))["users"][0]
    assert "password" not in saved
    assert saved["must_change_password"] is (flag is True)
    assert UserStore(users_file).get_user("legacy").password_change_required is (flag is True)


def test_self_registration_does_not_clear_other_users_initial_state(store):
    registered = store.create_registered_user("operator", "user@example.com", store.hash_password(STRONG_PASSWORD))
    assert registered.password_change_required is False
    assert UserStore(store.users_file).get_user("admin").password_change_required


@pytest.mark.parametrize("role", ["admin", "user"])
def test_admin_created_credentials_require_owner_change_after_restart(store, role):
    created = store.create_user("operator", STRONG_PASSWORD, role)
    assert created.password_change_required is True
    assert created.role == role
    restarted = UserStore(store.users_file)
    assert restarted.authenticate("operator", STRONG_PASSWORD).password_change_required is True
    changed = restarted.change_password("operator", STRONG_PASSWORD, NEW_STRONG_PASSWORD)
    assert changed.password_change_required is False
    assert changed.password_version == created.password_version + 1
    assert changed.token_version == created.token_version + 1
    assert UserStore(store.users_file).authenticate("operator", NEW_STRONG_PASSWORD).password_change_required is False


@pytest.mark.parametrize("pending_change", [True, False])
def test_role_only_update_preserves_password_change_state(store, pending_change):
    store.create_user("operator", STRONG_PASSWORD)
    if not pending_change:
        store.change_password("operator", STRONG_PASSWORD, NEW_STRONG_PASSWORD)
    before = store.get_user("operator")
    updated = store.update_user("operator", role="admin")
    assert updated.role == "admin"
    assert updated.password_change_required is pending_change
    assert updated.password_version == before.password_version
    assert updated.token_version == before.token_version
    assert UserStore(store.users_file).get_user("operator") == updated


def test_failed_admin_reset_preserves_password_state_and_versions(store, monkeypatch):
    import auth_server.users as users_module

    store.create_registered_user("operator", "user@example.com", store.hash_password(STRONG_PASSWORD))
    before = store.get_user("operator")
    original_replace = users_module.os.replace

    def fail_replace(*_args):
        raise OSError("synthetic write failure")

    monkeypatch.setattr(users_module.os, "replace", fail_replace)
    with pytest.raises(OSError, match="synthetic write failure"):
        store.update_user("operator", password=NEW_STRONG_PASSWORD)
    assert store.get_user("operator") == before
    assert UserStore(store.users_file).get_user("operator") == before
    assert store.authenticate("operator", STRONG_PASSWORD).password_change_required is False
    assert store.authenticate("operator", NEW_STRONG_PASSWORD) is None
    monkeypatch.setattr(users_module.os, "replace", original_replace)
    updated = store.update_user("operator", password=NEW_STRONG_PASSWORD)
    assert updated.password_change_required is True
    assert updated.password_version == before.password_version + 1
    assert updated.token_version == before.token_version + 1
    restarted = UserStore(store.users_file)
    assert restarted.get_user("operator") == updated
    assert restarted.change_password("operator", NEW_STRONG_PASSWORD, STRONG_PASSWORD).password_change_required is False


def test_concurrent_initial_password_changes_only_one_can_succeed(store):
    def change(new_password):
        try:
            return store.change_password("admin", BOOTSTRAP_ADMIN_PASSWORD, new_password)
        except ValueError:
            return None

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(change, [STRONG_PASSWORD, NEW_STRONG_PASSWORD]))
    assert sum(result is not None for result in results) == 1
    assert store.get_user("admin").token_version == 2
