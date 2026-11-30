import logging
import sys
from server.adapters.aide_adapter import AIDEAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

adapter = AIDEAdapter()
logger.info("Detecting image...")
result = adapter.detect("uploads/cc13223d.png")
logger.info('Result: %s', result)
