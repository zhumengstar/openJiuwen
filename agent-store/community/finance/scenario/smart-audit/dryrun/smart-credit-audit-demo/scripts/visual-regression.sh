#!/bin/bash
# Visual Regression Test Runner Script
# 视觉回归测试运行脚本

set -e

echo "🎨 首页视觉回归测试工具"
echo "================================"
echo ""

# 检查参数
ACTION="${1:-run}"

case "$ACTION" in
  "generate"|"update"|"-u"|"--update")
    echo "📸 生成基准快照模式"
    echo "--------------------------------"
    echo "⚠️  注意: 这将更新所有基准快照！"
    echo ""
    read -p "确认继续? (y/N): " -n 1 -r
    echo
    if [[ $REPLY =~ ^[Yy]$ ]]; then
      echo "🚀 生成基准快照..."
      npx playwright test e2e/homepage-visual-regression.spec.ts \
        --update-snapshots \
        --project=chromium \
        --reporter=list
      echo ""
      echo "✅ 基准快照已生成！"
      echo "📁 快照位置: e2e/homepage-visual-regression.spec.ts-snapshots/chromium/"
    else
      echo "❌ 已取消"
      exit 0
    fi
    ;;

  "run"|"test"|"-t"|"--test")
    echo "🧪 运行视觉回归测试"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts \
      --project=chromium \
      --reporter=list
    echo ""
    echo "✅ 测试完成！"
    ;;

  "ui"|"-i"|"--ui")
    echo "🎭 UI 模式（可视化调试）"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts --ui
    ;;

  "desktop"|"-d"|"--desktop")
    echo "🖥️  仅运行桌面端测试"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts \
      -g "桌面端" \
      --project=chromium \
      --reporter=list
    ;;

  "mobile"|"-m"|"--mobile")
    echo "📱 仅运行移动端测试"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts \
      -g "移动端" \
      --project=chromium \
      --reporter=list
    ;;

  "hover"|"-h"|"--hover")
    echo "🎯 仅运行悬停效果测试"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts \
      -g "悬停" \
      --project=chromium \
      --reporter=list
    ;;

  "dark"|"--dark")
    echo "🌙 仅运行深色模式测试"
    echo "--------------------------------"
    echo ""
    npx playwright test e2e/homepage-visual-regression.spec.ts \
      -g "深色模式" \
      --project=chromium \
      --reporter=list
    ;;

  "report"|"-r"|"--report")
    echo "📊 打开测试报告"
    echo "--------------------------------"
    echo ""
    npx playwright show-report
    ;;

  "help"|"-help"|"--help")
    echo "使用方法:"
    echo ""
    echo "  ./scripts/visual-regression.sh [命令]"
    echo ""
    echo "可用命令:"
    echo ""
    echo "  generate, update, -u, --update"
    echo "      生成/更新基准快照"
    echo ""
    echo "  run, test, -t, --test (默认)"
    echo "      运行视觉回归测试"
    echo ""
    echo "  ui, -i, --ui"
    echo "      以 UI 模式运行（可视化调试）"
    echo ""
    echo "  desktop, -d, --desktop"
    echo "      仅运行桌面端测试"
    echo ""
    echo "  mobile, -m, --mobile"
    echo "      仅运行移动端测试"
    echo ""
    echo "  hover, -h, --hover"
    echo "      仅运行悬停效果测试"
    echo ""
    echo "  dark, --dark"
    echo "      仅运行深色模式测试"
    echo ""
    echo "  report, -r, --report"
    echo "      打开测试报告"
    echo ""
    echo "  help, -help, --help"
    echo "      显示此帮助信息"
    echo ""
    echo "示例:"
    echo ""
    echo "  # 生成基准快照"
    echo "  ./scripts/visual-regression.sh generate"
    echo ""
    echo "  # 运行所有测试"
    echo "  ./scripts/visual-regression.sh run"
    echo ""
    echo "  # UI 模式调试"
    echo "  ./scripts/visual-regression.sh ui"
    echo ""
    echo "  # 仅测试桌面端"
    echo "  ./scripts/visual-regression.sh desktop"
    echo ""
    ;;

  *)
    echo "❌ 未知命令: $ACTION"
    echo ""
    echo "使用 './scripts/visual-regression.sh help' 查看帮助"
    exit 1
    ;;
esac

exit 0
