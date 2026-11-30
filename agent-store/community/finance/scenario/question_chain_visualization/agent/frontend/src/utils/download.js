/**
 * 触发浏览器下载文件
 * @param {Blob|string} content 文件内容或 Blob
 * @param {string} filename 文件名
 * @param {string} [mimeType] MIME 类型（content 为 string 时需要）
 */
export function downloadBlob(content, filename, mimeType = 'application/octet-stream') {
    const blob = content instanceof Blob ? content : new Blob([content], { type: mimeType });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
}

const MAX_FILE_BASE_LENGTH = 32;

/**
 * 将 LLM 报告标题清理为简洁、合法的文件名主体。
 * @param {string} name
 * @returns {string}
 */
export function safeFilename(name) {
    let cleaned = String(name || '')
        .trim()
        .replace(/^[#\s]+/, '')
        .replace(/[<>:"/\\|?*]/g, '_')
        .replace(/\s+/g, ' ')
        .replace(/^[ .]+|[ .]+$/g, '')
        .replace(/^[“”"'《》]+|[“”"'《》]+$/g, '')
        .replace(/(?:深度研究报告|深度分析报告|研究报告|分析报告)$/, '')
        .replace(/[ _.-]+$/g, '');

    // 按 Unicode 码点截断，避免截断 Emoji 等多字节字符
    cleaned = Array.from(cleaned)
        .slice(0, MAX_FILE_BASE_LENGTH)
        .join('')
        .replace(/[ _.-]+$/g, '');
    return cleaned || '研究报告';
}
