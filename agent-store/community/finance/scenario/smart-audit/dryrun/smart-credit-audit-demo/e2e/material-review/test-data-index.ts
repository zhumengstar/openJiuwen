/**
 * Test Data Index for Material Review E2E Tests
 *
 * This file contains absolute paths to test data files used in material review tests.
 * All paths are verified to exist in the repository.
 *
 * Data Sources:
 * - Bad Case: Reflective bank statement images (反光流水) with quality issues
 * - Good Case: Normal bank statement images (正常流水) with clean quality
 *
 * Created: 2026-01-28
 */

const BASE_PATH = 'docs/展示材料/材料审核/流水';

export const TEST_DATA_PATHS = {
  /**
   * Bad Case: Reflective bank statement with image quality issues
   *
   * Contains:
   * - 3 JPG images with reflective lighting issues
   * - 1 HTML file with parsed content and source image coordinates
   *
   * Expected Validation Result: Should flag quality issues
   */
  badCase: {
    images: [
      `${BASE_PATH}\\反光流水badcase\\反光流水第一页.jpg`,
      `${BASE_PATH}\\反光流水badcase\\反光流水第二页.jpg`,
      `${BASE_PATH}\\反光流水badcase\\反光流水第三页.jpg`
    ],
    parseHtml: `${BASE_PATH}\\反光流水badcase\\反光流水解析内容（包括源文件图片坐标）.html`,
    validation: null // No separate validation file - validation result is embedded in workflow
  },

  /**
   * Good Case: Normal bank statement with clean image quality
   *
   * Contains:
   * - 3 JPG images with clear, readable content
   * - 1 HTML file with parsed content and source image coordinates
   *
   * Expected Validation Result: Should pass all quality checks
   */
  goodCase: {
    images: [
      `${BASE_PATH}\\正常流水goodcase\\正常流水第一页.jpg`,
      `${BASE_PATH}\\正常流水goodcase\\正常流水第二页.jpg`,
      `${BASE_PATH}\\正常流水goodcase\\正常流水第三页.jpg`
    ],
    parseHtml: `${BASE_PATH}\\正常流水goodcase\\正常流水解析页面（包含源文件图片的坐标）.html`,
    validation: null // No separate validation file - validation result is embedded in workflow
  }
};

/**
 * Test Case Metadata
 */
export const TEST_CASE_METADATA = {
  badCase: {
    name: '反光流水 (Reflective Bank Statement)',
    description: 'Bank statement images with reflective lighting issues that should be flagged during material review',
    expectedIssues: [
      'Image quality issues',
      'Reflective glare affecting readability',
      'Potential OCR accuracy degradation'
    ],
    applicantId: 'CR0000000002',
    applicantName: '客户甲',
    bankAccount: '00000000****0000000',
    bankName: '示例银行A'
  },
  goodCase: {
    name: '正常流水 (Normal Bank Statement)',
    description: 'Clean bank statement images with good quality that should pass all validation checks',
    expectedIssues: [],
    applicantId: 'CR0000000002',
    applicantName: '客户甲',
    bankAccount: '00000000****0000000',
    bankName: '示例银行A'
  }
};

/**
 * Helper Functions
 */

/**
 * Get all images for a test case
 */
export function getTestCaseImages(caseType: 'badCase' | 'goodCase'): string[] {
  return TEST_DATA_PATHS[caseType].images;
}

/**
 * Get parse HTML file for a test case
 */
export function getTestCaseParseHtml(caseType: 'badCase' | 'goodCase'): string {
  return TEST_DATA_PATHS[caseType].parseHtml;
}

/**
 * Get metadata for a test case
 */
export function getTestCaseMetadata(caseType: 'badCase' | 'goodCase') {
  return TEST_CASE_METADATA[caseType];
}

/**
 * Validate that all test data files exist
 *
 * @returns Array of missing file paths (empty if all files exist)
 */
export async function validateTestDataExists(): Promise<string[]> {
  const fs = await import('fs/promises');
  const missingFiles: string[] = [];

  for (const caseType of ['badCase', 'goodCase'] as const) {
    const images = TEST_DATA_PATHS[caseType].images;
    const parseHtml = TEST_DATA_PATHS[caseType].parseHtml;

    for (const image of images) {
      try {
        await fs.access(image);
      } catch {
        missingFiles.push(image);
      }
    }

    try {
      await fs.access(parseHtml);
    } catch {
      missingFiles.push(parseHtml);
    }
  }

  return missingFiles;
}

/**
 * File Information
 */
export const FILE_INFO = {
  badCase: {
    totalImages: 3,
    totalSize: '1.3 MB (approx)',
    imageFormat: 'JPG',
    htmlSize: '60 KB (approx)'
  },
  goodCase: {
    totalImages: 3,
    totalSize: '1.2 MB (approx)',
    imageFormat: 'JPG',
    htmlSize: '61 KB (approx)'
  }
};
