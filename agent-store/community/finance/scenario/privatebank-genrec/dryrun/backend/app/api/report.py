# backend/app/api/report.py
from fastapi import APIRouter, Depends
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.models.schemas import ReportRequest
from app.services.report_service import ReportService

router = APIRouter()


@router.post('/report/asset-allocation')
async def generate_report(req: ReportRequest, db: Session = Depends(get_db)):
    svc = ReportService(db)
    report = await svc.generate_report(req.customer_id, req.instruction)
    return report
