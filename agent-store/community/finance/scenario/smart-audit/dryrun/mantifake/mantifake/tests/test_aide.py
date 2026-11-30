import logging
from server.adapters.aide_adapter import AIDEAdapter
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

adapter = AIDEAdapter()
logger.info("Loading model...")
adapter.load_model()
logger.info("Model loaded successfully!")
