import logging
import argparse
import sys
import os

sys.path.append(os.path.dirname(os.path.abspath(__file__)))

from app import capture_baseline, init_detectors, load_history_from_disk
logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)



def main():
    parser = argparse.ArgumentParser(description="Capture detection baselines for an evaluation dataset.")
    parser.add_argument(
        "--dataset", type=str, required=True, help="Path to the dataset directory (e.g. datasets/golden_cases)")
    parser.add_argument("--scenario", type=str, required=True, help="Scenario ID (e.g. invoice)")
    parser.add_argument("--name", type=str, default=None, help="Optional name for this baseline snapshot")
    
    args = parser.parse_args()
    
    logger.info(f"Initializing detectors...")
    init_detectors()
    
    # Needs to be called so RESULTS_DIR and basic configurations are set up
    load_history_from_disk()
    
    dataset_dir = args.dataset
    if not os.path.isabs(dataset_dir):
        # Resolve relative to project root
        project_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        dataset_dir = os.path.join(project_root, dataset_dir)
        
    logger.info(f"\nCapturing baseline for dataset: {dataset_dir}")
    logger.info(f"Scenario: {args.scenario}")
    
    try:
        summary_path = capture_baseline(dataset_dir, args.scenario, baseline_name=args.name)
        logger.info(f"\n✅ Baseline captured successfully!")
        logger.info(f"Summary saved to: {summary_path}")
    except Exception as e:
        logger.warning(f"\n❌ Error capturing baseline: {str(e)}")
        sys.exit(1)

if __name__ == "__main__":
    main()
