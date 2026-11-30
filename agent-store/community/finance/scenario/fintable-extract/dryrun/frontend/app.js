'use strict';

// ========== 财报目录提取工具 - 前端逻辑 ==========

(function () {
    // ---- DOM引用 ----
    var dropzone = document.getElementById('uploadDropzone');
    var fileInput = document.getElementById('fileInput');
    var fileInfo = document.getElementById('fileInfo');
    var fileName = document.getElementById('fileName');
    var fileSize = document.getElementById('fileSize');
    var removeFileBtn = document.getElementById('removeFileBtn');
    var extractOptions = document.getElementById('extractOptions');
    var useLlmToggle = document.getElementById('useLlmToggle');
    var toggleText = document.getElementById('toggleText');
    var maxDepthSelect = document.getElementById('maxDepthSelect');
    var extractBtn = document.getElementById('extractBtn');
    var extractLoading = document.getElementById('extractLoading');
    var loadingText = document.getElementById('loadingText');
    var cacheNotice = document.getElementById('cacheNotice');
    var cacheNoticeText = document.getElementById('cacheNoticeText');
    var reparseBtn = document.getElementById('reparseBtn');
    var metaCard = document.getElementById('metaCard');
    var metaTable = document.getElementById('metaTable');
    var placeholderState = document.getElementById('placeholderState');
    var treeContainer = document.getElementById('treeContainer');
    var chapterCount = document.getElementById('chapterCount');
    var selectedCount = document.getElementById('selectedCount');
    var expandAllBtn = document.getElementById('expandAllBtn');
    var collapseAllBtn = document.getElementById('collapseAllBtn');
    var selectAllBtn = document.getElementById('selectAllBtn');
    var deselectAllBtn = document.getElementById('deselectAllBtn');
    var exportJsonBtn = document.getElementById('exportJsonBtn');
    var extractTablesBtn = document.getElementById('extractTablesBtn');
    var tablesCard = document.getElementById('tablesCard');
    var tablesBody = document.getElementById('tablesBody');
    var tablesContainer = document.getElementById('tablesContainer');
    var tablesLoading = document.getElementById('tablesLoading');
    var tableCount = document.getElementById('tableCount');
    var collapseTablesBtn = document.getElementById('collapseTablesBtn');
    var expandTablesBtn = document.getElementById('expandTablesBtn');
    var searchCard = document.getElementById('searchCard');
    var searchInput = document.getElementById('searchInput');
    var searchBtn = document.getElementById('searchBtn');
    var searchResults = document.getElementById('searchResults');
    var statusText = document.getElementById('statusText');

    // ---- 状态 ----
    var selectedFile = null;
    var treeData = null;
    var currentNodeCount = 0;
    var currentFileHash = null;
    var forceReparse = false;

    // ---- 后端API地址（同源部署，使用相对路径） ----
    var API_BASE = '';

    // ========== 工具函数 ==========

    function formatFileSize(bytes) {
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
    }

    function escapeHtml(s) {
        if (s == null) return '';
        var div = document.createElement('div');
        div.textContent = s;
        return div.innerHTML;
    }

    function setStatus(msg, type) {
        statusText.textContent = msg;
        statusText.className = '';
        if (type) statusText.classList.add(type);
    }

    // ========== Toast通知 ==========

    function showToast(msg, type) {
        type = type || 'info';
        var container = document.querySelector('.toast-container');
        if (!container) {
            container = document.createElement('div');
            container.className = 'toast-container';
            document.body.appendChild(container);
        }
        var item = document.createElement('div');
        item.className = 'toast-item ' + type;
        item.textContent = msg;
        container.appendChild(item);
        setTimeout(function () {
            item.style.opacity = '0';
            item.style.transition = 'opacity 0.3s';
            setTimeout(function () { item.remove(); }, 300);
        }, 3500);
    }

    // ========== 文件选择 ==========

    function handleFileSelect(file) {
        if (!file) return;
        if (!file.name.toLowerCase().endsWith('.pdf')) {
            showToast('仅支持PDF格式文件', 'error');
            return;
        }
        if (file.size > 50 * 1024 * 1024) {
            showToast('文件大小不能超过50MB', 'error');
            return;
        }

        selectedFile = file;
        currentFileHash = null;
        forceReparse = false;
        fileName.textContent = file.name;
        fileSize.textContent = formatFileSize(file.size);

        fileInfo.style.display = 'block';
        extractOptions.style.display = 'block';
        extractBtn.style.display = 'flex';
        extractBtn.innerHTML = '<i class="fas fa-magic"></i> 开始提取目录';
        cacheNotice.style.display = 'none';
        dropzone.classList.add('has-file');

        setStatus('文件已就绪，点击"开始提取目录"', 'info');
    }

    function clearFile() {
        selectedFile = null;
        treeData = null;
        currentFileHash = null;
        forceReparse = false;
        fileInput.value = '';
        fileInfo.style.display = 'none';
        extractOptions.style.display = 'none';
        extractBtn.style.display = 'none';
        extractLoading.style.display = 'none';
        cacheNotice.style.display = 'none';
        metaCard.style.display = 'none';
        dropzone.classList.remove('has-file');
        treeContainer.style.display = 'none';
        treeContainer.innerHTML = '';
        placeholderState.style.display = 'flex';
        chapterCount.style.display = 'none';
        chapterCount.textContent = '';
        selectedCount.style.display = 'none';
        selectedCount.textContent = '';
        tablesCard.style.display = 'none';
        tablesContainer.innerHTML = '';
        tableCount.textContent = '';
        searchCard.style.display = 'none';
        searchResults.style.display = 'none';
        searchInput.value = '';
        currentNodeCount = 0;
        setStatus('就绪');
    }

    // ========== 事件绑定 ==========

    dropzone.addEventListener('click', function () {
        if (extractLoading.style.display !== 'none') return;
        fileInput.click();
    });

    fileInput.addEventListener('change', function (e) {
        if (e.target.files.length > 0) handleFileSelect(e.target.files[0]);
    });

    removeFileBtn.addEventListener('click', function (e) {
        e.stopPropagation();
        clearFile();
        setStatus('就绪');
    });

    dropzone.addEventListener('dragover', function (e) {
        e.preventDefault();
        e.stopPropagation();
        if (extractLoading.style.display === 'none') dropzone.classList.add('drag-over');
    });

    dropzone.addEventListener('dragleave', function (e) {
        e.preventDefault();
        e.stopPropagation();
        dropzone.classList.remove('drag-over');
    });

    dropzone.addEventListener('drop', function (e) {
        e.preventDefault();
        e.stopPropagation();
        dropzone.classList.remove('drag-over');
        if (extractLoading.style.display !== 'none') return;
        if (e.dataTransfer.files.length > 0) handleFileSelect(e.dataTransfer.files[0]);
    });

    useLlmToggle.addEventListener('change', function () {
        toggleText.textContent = useLlmToggle.checked
            ? 'AI智能提取（混合模式，自动补充页码）'
            : '正则提取（快速，适合标准格式）';
        if (selectedFile) {
            cacheNotice.style.display = 'none';
            startExtraction(false);
        }
    });

    maxDepthSelect.addEventListener('change', function () {
        if (selectedFile) {
            cacheNotice.style.display = 'none';
            startExtraction(forceReparse);
        }
    });

    extractBtn.addEventListener('click', function () {
        if (!selectedFile) {
            showToast('请先选择PDF文件', 'warning');
            return;
        }
        startExtraction(forceReparse);
    });

    reparseBtn.addEventListener('click', function () {
        forceReparse = true;
        cacheNotice.style.display = 'none';
        extractBtn.style.display = 'flex';
        extractBtn.innerHTML = '<i class="fas fa-sync-alt"></i> 强制重新解析';
        startExtraction(true);
    });

    // 选择/取消全选
    selectAllBtn.addEventListener('click', function () { setAllCheckboxes(true); });
    deselectAllBtn.addEventListener('click', function () { setAllCheckboxes(false); });

    expandAllBtn.addEventListener('click', function () { expandAllNodes(); });
    collapseAllBtn.addEventListener('click', function () { collapseAllNodes(); });
    exportJsonBtn.addEventListener('click', function () { exportSelectedJson(); });

    // 提取表格
    extractTablesBtn.addEventListener('click', function () { startTableExtraction(); });
    collapseTablesBtn.addEventListener('click', function () { collapseAllTables(); });
    expandTablesBtn.addEventListener('click', function () { expandAllTables(); });

    // 章节搜索
    searchBtn.addEventListener('click', function () { performSearch(); });
    searchInput.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { performSearch(); }
    });

    // ========== 核心：提取目录 ==========

    function startExtraction(force) {
        extractBtn.style.display = 'none';
        extractLoading.style.display = 'flex';
        setStatus('正在提取目录...', 'loading');

        var useLlm = useLlmToggle.checked;
        var maxDepth = parseInt(maxDepthSelect.value) || 5;

        if (useLlm) {
            loadingText.textContent = '正在使用AI分析PDF目录结构（层级: ' + maxDepth + '），请耐心等待...';
        } else {
            loadingText.textContent = '正在解析PDF章节标题（层级: ' + maxDepth + '）...';
        }

        var formData = new FormData();
        formData.append('file', selectedFile);
        formData.append('use_llm', useLlm ? 'true' : 'false');
        formData.append('force', force ? 'true' : 'false');
        formData.append('max_depth', String(maxDepth));

        fetch(API_BASE + '/api/pdf/extract-toc', {
            method: 'POST',
            body: formData,
        })
            .then(function (response) {
                return response.text().then(function (text) {
                    if (text.trim().startsWith('<')) {
                        throw new Error('服务器返回了错误页面，请检查后端服务是否正常运行');
                    }
                    try { return JSON.parse(text); } catch (e) {
                        throw new Error('无法解析服务器响应: ' + text.substring(0, 100));
                    }
                });
            })
            .then(function (data) {
                if (data.code === 200) {
                    treeData = data.data;
                    currentFileHash = data.file_hash || null;

                    if (data.from_cache) {
                        showCacheNotice(data.cache_time);
                        setStatus('已加载缓存结果（' + data.cache_time + '），共 ' + currentNodeCount + ' 个章节', 'success');
                        showToast('该PDF已解析过，使用缓存结果（' + data.cache_time + '）', 'info');
                    } else {
                        cacheNotice.style.display = 'none';
                        setStatus('目录提取完成，共 ' + currentNodeCount + ' 个章节', 'success');
                        showToast('目录提取成功！共识别 ' + currentNodeCount + ' 个章节', 'success');
                    }

                    renderResult(data.data);
                } else {
                    throw new Error(data.message || '提取失败');
                }
            })
            .catch(function (err) {
                console.error('提取失败:', err);
                setStatus('提取失败: ' + err.message, 'error');
                showToast('提取失败: ' + err.message, 'error');
                extractBtn.style.display = 'flex';
            })
            .finally(function () {
                extractLoading.style.display = 'none';
            });
    }

    function showCacheNotice(cacheTime) {
        cacheNotice.style.display = 'block';
        cacheNoticeText.textContent = '该PDF曾于 ' + cacheTime + ' 解析过，已使用缓存结果。';
    }

    // ========== 渲染结果 ==========

    function renderResult(data) {
        var structure = data.structure || [];
        currentNodeCount = countNodes(structure);

        searchCard.style.display = 'flex';
        searchInput.value = '';
        searchResults.style.display = 'none';
        metaCard.style.display = 'flex';
        metaTable.innerHTML =
            '<tr><th>章节总数</th><td>' + currentNodeCount + '</td></tr>' +
            '<tr><th>提取方式</th><td>' + (useLlmToggle.checked ? 'AI智能提取' : '正则提取') + '</td></tr>' +
            '<tr><th>提取层级</th><td>' + (maxDepthSelect.value) + ' 层</td></tr>' +
            '<tr><th>顶层章节</th><td>' + structure.length + '</td></tr>';

        chapterCount.textContent = currentNodeCount + ' 个章节';
        chapterCount.style.display = 'inline-block';

        placeholderState.style.display = 'none';
        treeContainer.style.display = 'block';
        treeContainer.innerHTML = '';

        if (structure.length === 0) {
            treeContainer.innerHTML = '<div class="placeholder-state"><i class="fas fa-search placeholder-icon"></i>' +
                '<p class="placeholder-text">未提取到任何章节</p>' +
                '<p class="placeholder-hint">请尝试切换提取方式或检查PDF是否为扫描件</p></div>';
            selectedCount.style.display = 'none';
            return;
        }

        structure.forEach(function (node) {
            treeContainer.appendChild(buildTreeNode(node, 0));
        });

        // 默认展开到指定层级
        var depth = parseInt(maxDepthSelect.value) || 2;
        expandToLevel(depth);

        // 默认不选
        updateSelectedCount();
    }

    function countNodes(nodes) {
        var count = 0;
        nodes.forEach(function (node) {
            count++;
            if (node.nodes && node.nodes.length > 0) count += countNodes(node.nodes);
        });
        return count;
    }

    // ========== 构建树节点（含复选框） ==========

    function buildTreeNode(node, level) {
        var hasChildren = node.nodes && node.nodes.length > 0;
        var nodeId = node.node_id || 'node_' + Math.random().toString(36).substr(2, 8);

        var nodeDiv = document.createElement('div');
        nodeDiv.className = 'tree-node';

        // 节点内容行
        var contentDiv = document.createElement('div');
        contentDiv.className = 'tree-node-content level-' + level;

        // 展开/折叠箭头
        var toggle = document.createElement('span');
        toggle.className = 'tree-toggle' + (hasChildren ? ' expanded' : ' leaf');
        toggle.innerHTML = '<i class="fas fa-chevron-right"></i>';
        toggle.addEventListener('click', function (e) {
            e.stopPropagation();
            toggleNode(nodeDiv, toggle);
        });
        contentDiv.appendChild(toggle);

        // 复选框
        var checkbox = document.createElement('input');
        checkbox.type = 'checkbox';
        checkbox.className = 'tree-checkbox';
        checkbox.dataset.nodeId = nodeId;
        checkbox.checked = false;
        checkbox.addEventListener('change', function (e) {
            e.stopPropagation();
            propagateCheck(nodeDiv, checkbox.checked);
            updateSelectedCount();
        });
        contentDiv.appendChild(checkbox);

        // 节点图标
        var icon = document.createElement('span');
        icon.className = 'tree-node-icon';
        icon.innerHTML = hasChildren
            ? '<i class="fas fa-folder"></i>'
            : '<i class="fas fa-file-alt"></i>';
        contentDiv.appendChild(icon);

        // 节点标题
        var title = document.createElement('span');
        title.className = 'tree-node-title';
        title.textContent = node.title || '(无标题)';
        title.title = node.title || '';
        contentDiv.appendChild(title);

        // 页码信息
        if (node.start_page) {
            var pageBadge = document.createElement('span');
            pageBadge.className = 'tree-node-page';
            if (node.end_page && node.end_page !== node.start_page) {
                pageBadge.textContent = 'P' + node.start_page + '-' + node.end_page;
            } else {
                pageBadge.textContent = 'P' + node.start_page;
            }
            pageBadge.title = '起始页: ' + node.start_page + ', 结束页: ' + (node.end_page || node.start_page);
            contentDiv.appendChild(pageBadge);
        }

        nodeDiv.appendChild(contentDiv);

        // 子节点容器
        if (hasChildren) {
            var childrenDiv = document.createElement('div');
            childrenDiv.className = 'tree-children';
            node.nodes.forEach(function (child) {
                childrenDiv.appendChild(buildTreeNode(child, level + 1));
            });
            nodeDiv.appendChild(childrenDiv);
        }

        return nodeDiv;
    }

    // ========== 复选框逻辑 ==========

    function propagateCheck(nodeDiv, checked) {
        // 子节点跟随
        var childCheckboxes = nodeDiv.querySelectorAll(':scope > .tree-children .tree-checkbox');
        childCheckboxes.forEach(function (cb) { cb.checked = checked; });
        // 父节点联动
        updateParentCheckbox(nodeDiv);
    }

    function updateParentCheckbox(nodeDiv) {
        var parentTreeNode = nodeDiv.parentElement;
        while (parentTreeNode) {
            if (parentTreeNode.classList.contains('tree-children')) {
                var parentNode = parentTreeNode.parentElement;
                var parentCb = parentNode.querySelector(':scope > .tree-node-content .tree-checkbox');
                if (parentCb) {
                    var siblings = parentTreeNode.children;
                    var allChecked = true, allUnchecked = true;
                    for (var i = 0; i < siblings.length; i++) {
                        var sibCb = siblings[i].querySelector(':scope > .tree-node-content .tree-checkbox');
                        if (sibCb) {
                            if (sibCb.checked) allUnchecked = false;
                            else allChecked = false;
                        }
                    }
                    parentCb.checked = allChecked;
                    parentCb.indeterminate = !allChecked && !allUnchecked;
                }
                parentTreeNode = parentNode.parentElement;
            } else if (parentTreeNode.classList.contains('tree-container')) {
                break;
            } else {
                parentTreeNode = parentTreeNode.parentElement;
            }
        }
    }

    function setAllCheckboxes(checked) {
        var allCb = treeContainer.querySelectorAll('.tree-checkbox');
        allCb.forEach(function (cb) { cb.checked = checked; cb.indeterminate = false; });
        updateSelectedCount();
    }

    function getSelectedNodes() {
        var selected = [];
        function collect(nodes) {
            nodes.forEach(function (node) {
                var cb = treeContainer.querySelector('[data-node-id="' + node.node_id + '"]');
                // fallback: 通过 title 查找
                if (!cb) {
                    var allCbs = treeContainer.querySelectorAll('.tree-checkbox');
                    for (var i = 0; i < allCbs.length; i++) {
                        var titleEl = allCbs[i].parentElement.querySelector('.tree-node-title');
                        if (titleEl && titleEl.textContent === node.title) {
                            cb = allCbs[i];
                            break;
                        }
                    }
                }
                if (cb && cb.checked) {
                    selected.push({
                        title: node.title,
                        start_page: node.start_page,
                        end_page: node.end_page,
                        level: node.level,
                    });
                }
                if (node.nodes && node.nodes.length > 0) collect(node.nodes);
            });
        }
        collect(treeData ? treeData.structure : []);
        return selected;
    }

    function updateSelectedCount() {
        var sel = getSelectedNodes();
        selectedCount.textContent = '已选 ' + sel.length + ' / ' + currentNodeCount;
        selectedCount.style.display = 'inline-block';
    }

    // ========== 树操作 ==========

    function toggleNode(nodeDiv, toggle) {
        var children = nodeDiv.querySelector('.tree-children');
        if (!children) return;
        if (children.classList.contains('collapsed')) {
            children.classList.remove('collapsed');
            toggle.classList.add('expanded');
            toggle.classList.remove('leaf');
        } else {
            children.classList.add('collapsed');
            toggle.classList.remove('expanded');
        }
    }

    function expandAllNodes() {
        treeContainer.querySelectorAll('.tree-children').forEach(function (c) { c.classList.remove('collapsed'); });
        treeContainer.querySelectorAll('.tree-toggle').forEach(function (t) {
            if (!t.classList.contains('leaf')) t.classList.add('expanded');
        });
    }

    function collapseAllNodes() {
        treeContainer.querySelectorAll('.tree-children').forEach(function (c) { c.classList.add('collapsed'); });
        treeContainer.querySelectorAll('.tree-toggle').forEach(function (t) { t.classList.remove('expanded'); });
    }

    function expandToLevel(maxLevel) {
        collapseAllNodes();
        function expand(container, cur) {
            if (cur >= maxLevel) return;
            container.querySelectorAll(':scope > .tree-node > .tree-children').forEach(function (child) {
                child.classList.remove('collapsed');
                var t = child.parentElement.querySelector('.tree-toggle');
                if (t) t.classList.add('expanded');
                expand(child, cur + 1);
            });
        }
        expand(treeContainer, 0);
    }

    // ========== 导出已选JSON ==========

    function exportSelectedJson() {
        if (!treeData) {
            showToast('没有可导出的数据', 'warning');
            return;
        }
        var selected = getSelectedNodes();
        if (selected.length === 0) {
            showToast('请至少选择一个章节', 'warning');
            return;
        }
        var exportData = {
            doc_name: treeData.doc_name,
            export_time: new Date().toISOString(),
            total_selected: selected.length,
            chapters: selected,
        };
        var jsonStr = JSON.stringify(exportData, null, 2);
        var blob = new Blob([jsonStr], { type: 'application/json' });
        var url = URL.createObjectURL(blob);
        var a = document.createElement('a');
        a.href = url;
        a.download = (treeData.doc_name || 'toc') + '_selected.json';
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        URL.revokeObjectURL(url);
        showToast('已导出 ' + selected.length + ' 个选中章节', 'success');
    }

    // ========== 表格提取 ==========

    function getCheckedChapters() {
        // 收集所有 checkbox 状态
        var checkedTitles = {};
        var allCbs = treeContainer.querySelectorAll('.tree-checkbox');
        allCbs.forEach(function (cb) {
            var titleEl = cb.parentElement.querySelector('.tree-node-title');
            if (titleEl && cb.checked) {
                checkedTitles[titleEl.textContent] = true;
            }
        });

        // 从 treeData 中匹配
        var chapters = [];
        function collect(nodes) {
            nodes.forEach(function (node) {
                var title = node.title || '';
                if (checkedTitles[title]) {
                    var sp = node.start_page || 1;
                    var ep = node.end_page || sp;
                    chapters.push({
                        title: title,
                        start_page: sp,
                        end_page: ep,
                    });
                }
                if (node.nodes && node.nodes.length > 0) collect(node.nodes);
            });
        }
        if (treeData) collect(treeData.structure);
        return chapters;
    }

    function startTableExtraction() {
        if (!currentFileHash) {
            showToast('请先上传并解析PDF', 'warning');
            return;
        }
        var chapters = getCheckedChapters();
        if (chapters.length === 0) {
            showToast('请至少勾选一个章节', 'warning');
            return;
        }

        // 检查页码有效性
        var noPageChapters = chapters.filter(function(c) {
            return !c.start_page || c.start_page === '?' || c.start_page < 1;
        });
        if (noPageChapters.length === chapters.length) {
            showToast('所选章节均无页码信息，请重新解析PDF（可能是API配置问题）', 'error');
            return;
        }
        if (noPageChapters.length > 0) {
            showToast('跳过 ' + noPageChapters.length + ' 个无页码的章节', 'warning');
            chapters = chapters.filter(function(c) {
                return c.start_page && c.start_page !== '?' && c.start_page >= 1;
            });
        }

        tablesCard.style.display = 'flex';
        tablesLoading.style.display = 'flex';
        tablesContainer.innerHTML = '';
        tableCount.textContent = '';
        setStatus('正在提取表格...', 'loading');

        fetch(API_BASE + '/api/pdf/extract-tables', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                file_hash: currentFileHash,
                chapters: chapters,
            }),
        })
            .then(function (r) { return r.json(); })
            .then(function (data) {
                if (data.code === 200) {
                    renderTableResults(data.data);
                    var totalTables = data.data.reduce(function (sum, ch) { return sum + (ch.table_count || 0); }, 0);
                    tableCount.textContent = totalTables + ' 个表格';
                    setStatus('表格提取完成，共 ' + totalTables + ' 个', 'success');
                    showToast('表格提取完成！共 ' + totalTables + ' 个表格', 'success');
                } else {
                    throw new Error(data.message || '提取失败');
                }
            })
            .catch(function (err) {
                console.error('表格提取失败:', err);
                setStatus('表格提取失败: ' + err.message, 'error');
                showToast('表格提取失败: ' + err.message, 'error');
            })
            .finally(function () {
                tablesLoading.style.display = 'none';
            });
    }

    function renderTableResults(chapterResults) {
        tablesContainer.innerHTML = '';

        if (!chapterResults || chapterResults.length === 0) {
            tablesContainer.innerHTML = '<p class="tables-empty">未提取到任何表格</p>';
            return;
        }

        chapterResults.forEach(function (ch, chIdx) {
            var section = document.createElement('div');
            section.className = 'table-section';

            var header = document.createElement('div');
            header.className = 'table-section-header';
            header.innerHTML =
                '<i class="fas fa-chevron-down"></i>' +
                '<span class="table-section-title">' + escapeHtml(ch.title) + '</span>' +
                '<span class="table-section-pages">P' + ch.start_page + '-' + ch.end_page + '</span>' +
                '<span class="table-section-count">' + (ch.table_count || 0) + ' 个表格</span>';
            header.addEventListener('click', function () {
                var body = this.nextElementSibling;
                if (body) {
                    body.classList.toggle('collapsed');
                    var icon = this.querySelector('i');
                    if (icon) icon.classList.toggle('fa-chevron-right');
                    if (icon) icon.classList.toggle('fa-chevron-down');
                }
            });
            section.appendChild(header);

            var body = document.createElement('div');
            body.className = 'table-section-body';

            if (ch.tables && ch.tables.length > 0) {
                ch.tables.forEach(function (t, tIdx) {
                    body.appendChild(buildTableElement(t, tIdx));
                });
            } else {
                body.innerHTML = '<p class="tables-empty-msg">该章节未提取到表格</p>';
            }

            section.appendChild(body);
            tablesContainer.appendChild(section);
        });
    }

    function buildTableElement(table, idx) {
        var wrapper = document.createElement('div');
        wrapper.className = 'table-block';

        var info = document.createElement('div');
        info.className = 'table-block-info';
        info.innerHTML =
            '<span>表格 ' + (idx + 1) + '</span>' +
            '<span>第 ' + table.page + ' 页</span>' +
            '<span>' + table.row_count + ' 行 × ' + table.columns + ' 列</span>' +
            (table.accuracy > 0 ? '<span>准确率: ' + table.accuracy + '%</span>' : '');

        var scrollWrap = document.createElement('div');
        scrollWrap.className = 'table-scroll';

        var htmlTable = document.createElement('table');
        htmlTable.className = 'extracted-table';

        if (table.headers && table.headers.length > 0) {
            var thead = document.createElement('thead');
            var tr = document.createElement('tr');
            table.headers.forEach(function (h) {
                var th = document.createElement('th');
                th.textContent = h;
                tr.appendChild(th);
            });
            thead.appendChild(tr);
            htmlTable.appendChild(thead);
        }

        if (table.rows && table.rows.length > 0) {
            var tbody = document.createElement('tbody');
            table.rows.forEach(function (row) {
                var tr = document.createElement('tr');
                row.forEach(function (cell) {
                    var td = document.createElement('td');
                    td.textContent = cell;
                    tr.appendChild(td);
                });
                tbody.appendChild(tr);
            });
            htmlTable.appendChild(tbody);
        }

        scrollWrap.appendChild(htmlTable);
        wrapper.appendChild(info);
        wrapper.appendChild(scrollWrap);

        return wrapper;
    }

    function collapseAllTables() {
        tablesContainer.querySelectorAll('.table-section-body').forEach(function (b) {
            b.classList.add('collapsed');
        });
        tablesContainer.querySelectorAll('.table-section-header i').forEach(function (i) {
            i.classList.remove('fa-chevron-down');
            i.classList.add('fa-chevron-right');
        });
    }

    function expandAllTables() {
        tablesContainer.querySelectorAll('.table-section-body').forEach(function (b) {
            b.classList.remove('collapsed');
        });
        tablesContainer.querySelectorAll('.table-section-header i').forEach(function (i) {
            i.classList.remove('fa-chevron-right');
            i.classList.add('fa-chevron-down');
        });
    }

    // ========== 章节搜索 ==========

    function performSearch() {
        var query = searchInput.value.trim();
        if (!query) {
            showToast('请输入搜索关键词', 'warning');
            return;
        }
        if (!currentFileHash) {
            showToast('请先上传并解析PDF', 'warning');
            return;
        }

        setStatus('正在搜索...', 'loading');

        fetch(API_BASE + '/api/pdf/search-chapters', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                query: query,
                top_k: 5,
            }),
        })
            .then(function (r) { return r.json(); })
            .then(function (data) {
                if (data.code === 200) {
                    showSearchResults(data.data, query);
                } else {
                    showToast(data.message || '搜索失败', 'error');
                    setStatus('搜索失败', 'error');
                }
            })
            .catch(function (err) {
                console.error('搜索失败:', err);
                showToast('搜索失败: ' + err.message, 'error');
                setStatus('搜索失败', 'error');
            });
    }

    function showSearchResults(matches, query) {
        searchResults.style.display = 'block';

        if (!matches || matches.length === 0) {
            searchResults.innerHTML =
                '<p class="search-no-result">未找到匹配"<b>' + escapeHtml(query) + '</b>"的章节</p>';
            setStatus('未找到匹配章节', 'info');
            return;
        }

        setStatus('找到 ' + matches.length + ' 个匹配章节', 'success');

        var html = '<p class="search-summary">找到 <b>' + matches.length +
            '</b> 个匹配 "<b>' + escapeHtml(query) + '</b>" 的章节：</p>';
        html += '<div class="search-match-list">';

        matches.forEach(function (m, idx) {
            var scorePct = Math.round(m.score * 100);
            var scoreClass = scorePct > 70 ? 'high' : (scorePct > 40 ? 'mid' : 'low');
            html += '<div class="search-match-item">' +
                '<span class="search-match-score ' + scoreClass + '">' + scorePct + '%</span>' +
                '<span class="search-match-title">' + escapeHtml(m.title) + '</span>' +
                '<span class="search-match-page">P' + (m.start_page || '?') + '-' + (m.end_page || '?') + '</span>' +
                '<button class="btn btn-sm btn-outline-success search-match-ok" data-idx="' + idx +
                '" data-title="' + escapeHtml(m.title) + '"><i class="fas fa-check"></i> 确认</button>' +
                '<button class="btn btn-sm btn-outline-secondary search-match-cancel" data-idx="' + idx +
                '"><i class="fas fa-times"></i> 取消</button>' +
                '</div>';
        });
        html += '</div>';

        searchResults.innerHTML = html;

        // Bind confirm/cancel buttons
        searchResults.querySelectorAll('.search-match-ok').forEach(function (btn) {
            btn.addEventListener('click', function () {
                var title = btn.dataset.title;
                var matched = false;
                // Find matching checkbox in tree and check it
                var allCbs = treeContainer.querySelectorAll('.tree-checkbox');
                allCbs.forEach(function (cb) {
                    var titleEl = cb.parentElement.querySelector('.tree-node-title');
                    if (titleEl && titleEl.textContent.trim() === title) {
                        cb.checked = true;
                        propagateCheck(cb.closest('.tree-node'), true);
                        matched = true;
                    }
                });
                if (matched) {
                    btn.classList.remove('btn-outline-success');
                    btn.classList.add('btn-success');
                    btn.innerHTML = '<i class="fas fa-check"></i> 已选';
                    btn.disabled = true;
                    updateSelectedCount();
                    showToast('已勾选: ' + title, 'success');
                }
            });
        });

        searchResults.querySelectorAll('.search-match-cancel').forEach(function (btn) {
            btn.addEventListener('click', function () {
                btn.closest('.search-match-item').style.opacity = '0.3';
                btn.disabled = true;
            });
        });
    }

    // ========== 初始化 ==========

    function init() {
        setStatus('就绪');
        // Ready - initialized
    }

    init();
})();
