// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
const MARKDOWN_MIME = 'text/markdown;charset=utf-8';
const MARKDOWN_EXTENSION_PATTERN = /\.(?:md|markdown)$/i;
// Characters rejected by Windows, macOS or Linux file systems.
const ILLEGAL_FILE_NAME_CHARS = /[<>:"/\\|?*\p{Cc}]/gu;
const WINDOWS_RESERVED_NAME = /^(?:con|prn|aux|nul|com\d|lpt\d)$/i;
const MAX_BASE_NAME_LENGTH = 80;
const MAX_QUESTION_NAME_LENGTH = 30;
const DEFAULT_BASE_NAME = '问答导出';
// Lets the browser reopen the directory the user last exported to.
const PICKER_ID = 'chat-markdown-export';
const PICKER_TYPES = [
  {
    description: 'Markdown 文档',
    accept: { 'text/markdown': ['.md', '.markdown'] },
  },
];

const pad2 = (value) => `${value}`.padStart(2, '0');

const toDate = (value) => {
  if (value == null || value === '') {
    return null;
  }
  const date =
    value instanceof Date ?
      value :
      new Date(typeof value === 'number' ? value : String(value));
  return Number.isNaN(date.getTime()) ? null : date;
};

const dateParts = (date) => ({
  date: `${date.getFullYear()}${pad2(date.getMonth() + 1)}${pad2(date.getDate())}`,
  time: `${pad2(date.getHours())}${pad2(date.getMinutes())}${pad2(date.getSeconds())}`,
});

const truncateCodePoints = (text, maxLength) =>
  Array.from(text).slice(0, maxLength).join('');

const normalizeLineBreaks = (text) =>
  String(text ?? '').replace(/\r\n?/g, '\n').trim();

export function formatExportDateTime(value) {
  const date = toDate(value);
  if (!date) {
    return '';
  }
  return (
    `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ` +
    `${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`
  );
}

export function normalizeMarkdownFileName(input) {
  const raw = String(input ?? '').trim();
  const extensionMatch = raw.match(MARKDOWN_EXTENSION_PATTERN);
  const extension = extensionMatch ? extensionMatch[0].toLowerCase() : '.md';
  let baseName = (extensionMatch ? raw.slice(0, -extensionMatch[0].length) : raw)
    .replace(ILLEGAL_FILE_NAME_CHARS, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  baseName = truncateCodePoints(baseName, MAX_BASE_NAME_LENGTH)
    .replace(/^[.\s]+|[.\s]+$/g, '');
  if (!baseName) {
    baseName = DEFAULT_BASE_NAME;
  }
  if (WINDOWS_RESERVED_NAME.test(baseName)) {
    baseName = `${baseName}_`;
  }
  return `${baseName}${extension}`;
}

export function markdownBaseNameLength(fileName) {
  const value = String(fileName ?? '');
  const match = value.match(MARKDOWN_EXTENSION_PATTERN);
  return match ? value.length - match[0].length : value.length;
}

export function suggestMarkdownFileName({ question = '', at = null } = {}) {
  const firstLine =
    normalizeLineBreaks(question)
      .split('\n')
      .find((line) => line.trim()) || '';
  const topic = truncateCodePoints(firstLine.trim(), MAX_QUESTION_NAME_LENGTH);
  const date = toDate(at) || new Date();
  const parts = dateParts(date);
  const baseName = normalizeMarkdownFileName(topic || DEFAULT_BASE_NAME).replace(
    MARKDOWN_EXTENSION_PATTERN,
    '',
  );
  return `${baseName}-${parts.date}-${parts.time}.md`;
}

export function supportsSaveFilePicker(windowRef = globalThis) {
  return (
    typeof windowRef?.showSaveFilePicker === 'function' &&
    windowRef?.isSecureContext !== false
  );
}

// The picker opens straight from the click; the content is produced only once
// a file is chosen, so slow work (fetching full tool outputs) cannot expire
// the user gesture the picker needs.
export async function saveMarkdownWithPicker(produceText, suggestedName, options = {}) {
  const windowRef = options.windowRef ?? globalThis;
  let handle;
  try {
    handle = await windowRef.showSaveFilePicker({
      suggestedName,
      id: PICKER_ID,
      types: PICKER_TYPES,
    });
  } catch (error) {
    if (error?.name === 'AbortError') {
      return { status: 'cancelled', fileName: '', error: '' };
    }
    // Cross-origin frames, enterprise policy or a lost user gesture reject the
    // picker itself; the caller falls back to a regular download.
    return { status: 'unavailable', fileName: '', error: '' };
  }

  const fileName = handle?.name || suggestedName;
  let text;
  try {
    text = await produceText();
  } catch {
    return { status: 'error', fileName, error: '导出内容生成失败，请重试' };
  }
  let writable = null;
  try {
    writable = await handle.createWritable();
    await writable.write(text);
    await writable.close();
    return { status: 'saved', fileName, error: '' };
  } catch {
    try {
      await writable?.abort?.();
    } catch {
      // The original write failure is the one worth reporting.
    }
    return {
      status: 'error',
      fileName,
      error: '文件写入失败，请检查目录权限后重试',
    };
  }
}

export function downloadMarkdownFile(text, fileName, options = {}) {
  const documentRef = options.documentRef ?? globalThis.document;
  const urlApi = options.urlApi ?? globalThis.URL;
  const BlobRef = options.BlobRef ?? globalThis.Blob;
  const schedule =
    options.schedule ?? ((callback) => globalThis.setTimeout(callback, 0));
  if (
    !documentRef?.body ||
    typeof documentRef.createElement !== 'function' ||
    typeof urlApi?.createObjectURL !== 'function' ||
    typeof BlobRef !== 'function'
  ) {
    return { ok: false, error: '当前浏览器不支持文件下载' };
  }

  let objectUrl = '';
  let link = null;
  try {
    objectUrl = urlApi.createObjectURL(
      new BlobRef([text], { type: MARKDOWN_MIME }),
    );
    link = documentRef.createElement('a');
    link.href = objectUrl;
    link.download = fileName;
    link.rel = 'noopener';
    documentRef.body.appendChild(link);
    link.click();
    return { ok: true, error: '' };
  } catch {
    return { ok: false, error: '导出失败，请重试' };
  } finally {
    if (link?.parentNode) {
      link.parentNode.removeChild(link);
    }
    if (objectUrl) {
      schedule(() => {
        try {
          urlApi.revokeObjectURL?.(objectUrl);
        } catch {
          // Revocation only releases memory; the download has already started.
        }
      });
    }
  }
}
