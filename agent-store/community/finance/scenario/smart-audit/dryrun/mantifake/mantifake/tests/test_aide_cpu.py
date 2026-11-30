import logging
from server.adapters.aide_adapter import AIDEAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

adapter = AIDEAdapter()
adapter.device = "cpu"
adapter.load_model()
logger.info("Detecting image on CPU...")
result = adapter.detect("uploads/cc13223d.png")
logger.info('Result: %s', result)
