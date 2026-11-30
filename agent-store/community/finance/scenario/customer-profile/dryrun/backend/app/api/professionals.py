"""专业协作方 API。"""

from __future__ import annotations

from datetime import UTC, datetime

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.security.principal import PrincipalContext
from app.services.professionals import (
    create_party,
    decide_admission,
    list_packs,
    list_parties,
    party_to_dict,
    prepare_referral_pack,
    set_conflict,
)

router = APIRouter()


class PartyIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str
    profession: str
    qualification_refs: list[dict] = []
    case_scope: str = ""
    purpose: str = "customer_service"


class AdmissionIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    to_status: str
    valid_months: int = 12
    reviewer_note: str = ""


class ConflictIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    conflict_status: str


class PackIn(BaseModel):
    model_config = ConfigDict(extra="forbid")

    party_id: str
    customer_id: str
    case_ref: str
    purpose: str = "customer_service"


@router.post("/api/professionals/parties")
def post_party(
    body: PartyIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    row = create_party(
        session,
        principal=principal,
        name=body.name,
        profession=body.profession,
        qualification_refs=body.qualification_refs,
        case_scope=body.case_scope,
        purpose=body.purpose,
        now=datetime.now(UTC),
    )
    return party_to_dict(row)


@router.get("/api/professionals/parties")
def get_parties(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    return {"items": [party_to_dict(r) for r in list_parties(session, principal=principal)]}


@router.post("/api/professionals/parties/{party_id}/admission")
def post_admission(
    party_id: str,
    body: AdmissionIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    row = decide_admission(
        session,
        principal=principal,
        party_id=party_id,
        to_status=body.to_status,
        valid_months=body.valid_months,
        reviewer_note=body.reviewer_note,
        now=datetime.now(UTC),
    )
    return party_to_dict(row)


@router.post("/api/professionals/parties/{party_id}/conflict")
def post_conflict(
    party_id: str,
    body: ConflictIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    row = set_conflict(
        session, principal=principal, party_id=party_id, conflict_status=body.conflict_status, now=datetime.now(UTC)
    )
    return party_to_dict(row)


@router.post("/api/professionals/referral-packs")
def post_pack(
    body: PackIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """准备转介包（不满足不出包，missing_items 逐项可见；MVP 仅预览）。"""
    return prepare_referral_pack(
        session,
        principal=principal,
        party_id=body.party_id,
        customer_id=body.customer_id,
        case_ref=body.case_ref,
        purpose=body.purpose,
        now=datetime.now(UTC),
    )


@router.get("/api/professionals/referral-packs")
def get_packs(
    customer_id: str | None = None,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    return {"items": list_packs(session, principal=principal, customer_id=customer_id)}
