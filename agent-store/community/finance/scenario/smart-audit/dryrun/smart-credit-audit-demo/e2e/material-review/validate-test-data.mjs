/**
 * Validation Script for Material Review Test Data
 *
 * Run with: node e2e/material-review/validate-test-data.mjs
 */

import { readdir, access } from 'fs/promises';
import { join } from 'path';

const BASE_PATH = 'docs/展示材料/材料审核/流水';

const TEST_DATA_PATHS = {
  badCase: {
    dir: join(BASE_PATH, '反光流水badcase'),
    images: [
      '反光流水第一页.jpg',
      '反光流水第二页.jpg',
      '反光流水第三页.jpg'
    ],
    parseHtml: '反光流水解析内容（包括源文件图片坐标）.html'
  },
  goodCase: {
    dir: join(BASE_PATH, '正常流水goodcase'),
    images: [
      '正常流水第一页.jpg',
      '正常流水第二页.jpg',
      '正常流水第三页.jpg'
    ],
    parseHtml: '正常流水解析页面（包含源文件图片的坐标）.html'
  }
};

async function validateFiles() {
  console.log('='.repeat(60));
  console.log('Material Review Test Data Validation');
  console.log('='.repeat(60));
  console.log();

  let allValid = true;

  for (const [caseType, data] of Object.entries(TEST_DATA_PATHS)) {
    console.log(`${caseType === 'badCase' ? 'Bad Case' : 'Good Case'} (${data.dir}):`);

    // Check images
    for (const image of data.images) {
      const imagePath = join(data.dir, image);
      try {
        await access(imagePath);
        console.log(`  ✅ ${image}`);
      } catch {
        console.log(`  ❌ ${image} (NOT FOUND)`);
        allValid = false;
      }
    }

    // Check parse HTML
    const htmlPath = join(data.dir, data.parseHtml);
    try {
      await access(htmlPath);
      console.log(`  ✅ ${data.parseHtml}`);
    } catch {
      console.log(`  ❌ ${data.parseHtml} (NOT FOUND)`);
      allValid = false;
    }

    console.log();
  }

  console.log('='.repeat(60));
  if (allValid) {
    console.log('✅ All test data files exist and are ready for use!');
  } else {
    console.log('❌ Some test data files are missing. Please check the paths.');
    process.exit(1);
  }
  console.log('='.repeat(60));
}

validateFiles().catch(error => {
  console.error('Error validating test data:', error);
  process.exit(1);
});
