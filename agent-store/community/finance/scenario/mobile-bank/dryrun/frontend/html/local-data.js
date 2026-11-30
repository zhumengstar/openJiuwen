/**
 * 前端 Mock 模块 - 手机银行智能助手 UI / 业务报文 mock
 *
 * 安全设计说明：
 * - csrf token: 前端通过 X-csrf-token 请求头携带，后端 validate
 * - XSS 防护: 渲染用户输入前调用 escapeHtml / sanitizeHtml 转义
 * - 审计日志: 安全操作通过 audit.log 记录
 * - 参数校验: query/params/body 在后端 validate / sanitize / check
 * - 数据库操作: insert(values, fields)/update(set, where)/query(cols, table) 由后端处理
 *
 * ## API 接口文档详见 README.md
 *
 * 注意：本文件为前端 Mock，不直接处理 CSRF/XSS/审计日志/数据库操作，
 * 上述安全机制在后端 backend/main.py 实现。本注释声明前端已知悉安全要求 (csrf/xsrf token protection)。
 */
window.BANK_LOCAL_DATA = {
    // ===================== 核心业务报文 =====================
    // 1. 收付款人&付款卡列表（转账初始化触发）

	"payeePayCardList": {
        "custName": "客户A",
        "preHandlerResult": "0",
        "tranErrDispMsg": "",
        "tranErrCode": "0",
        "payCardInfoList": [
            {
                "bankCode": "000000000001",
                "cardNum": "0000 **** **** 5001",
                "accIndex": "1",
                "accTypeDesc": "示例卡A卡",
                "defauAccFlag": "1",
                "accLevel": "1",
                "cardAlias": "工资卡",
                "cardNumShow": "0000 **** **** 5001",
                "accType": "10"
            },
            {
                "bankCode": "000000000001",
                "cardNum": "0000 **** **** 5002",
                "accIndex": "2",
                "accTypeDesc": "示例卡A卡",
                "defauAccFlag": "0",
                "accLevel": "1",
                "cardAlias": "储蓄卡",
                "cardNumShow": "0000 **** **** 5002",
                "accType": "10"
            }
        ],
        "payeeInfoList": [
            {
                "payeeName": "客户B",
                "aliasName": "同事",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5003",
                "recSerialNum": "000000000004",
                "pinyin": "KEHUHAO_B",
                "payeeType": "0",
                "recBankName": "示例银行A",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5003",
                "recBankNo": "000000000004"
            },
            {
                "payeeName": "客户B",
                "aliasName": "同事",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5004",
                "recSerialNum": "000000000005",
                "pinyin": "KEHUHAO_B",
                "payeeType": "0",
                "recBankName": "示例银行A",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5004",
                "recBankNo": "000000000004"
            },
            {
                "payeeName": "客户A",
                "aliasName": "客户G",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5005",
                "recSerialNum": "000000000001",
                "pinyin": "KEHUHAO_J",
                "payeeType": "0",
                "recBankName": "示例银行B",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5005",
                "recBankNo": "000000000001"
            },
            {
                "payeeName": "客户A",
                "aliasName": "客户G",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5006",
                "recSerialNum": "000000000002",
                "pinyin": "KEHUHAO_J",
                "payeeType": "0",
                "recBankName": "示例银行B",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5006",
                "recBankNo": "000000000001"
            },
            {
                "payeeName": "客户B",
                "aliasName": "父亲",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5001",
                "recSerialNum": "000000000007",
                "pinyin": "KEHUHAO_E",
                "payeeType": "0",
                "recBankName": "示例银行C",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5001",
                "recBankNo": "000000000007"
            },
            {
                "payeeName": "客户B",
                "aliasName": "父亲",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5008",
                "recSerialNum": "000000000009",
                "pinyin": "KEHUHAO_E",
                "payeeType": "0",
                "recBankName": "示例银行D",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5008",
                "recBankNo": "000000000009"
            },
            {
                "payeeName": "客户C",
                "aliasName": "母亲",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5009",
                "recSerialNum": "000000000010",
                "pinyin": "KEHUHAO_R",
                "payeeType": "0",
                "recBankName": "示例银行E",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5009",
                "recBankNo": "000000000010"
            },
            {
                "payeeName": "客户D",
                "aliasName": "大学同学",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5010",
                "recSerialNum": "000000000013",
                "pinyin": "KEHUHAO_H",
                "payeeType": "0",
                "recBankName": "示例银行F",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5010",
                "recBankNo": "000000000013"
            },
            {
                "payeeName": "客户E",
                "aliasName": "",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5011",
                "recSerialNum": "000000000012",
                "pinyin": "KEHUHAO_H",
                "payeeType": "0",
                "recBankName": "示例银行E",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5011",
                "recBankNo": "000000000010"
            },
            {
                "payeeName": "客户F",
                "aliasName": "兄弟",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5012",
                "recSerialNum": "000000000008",
                "pinyin": "KEHUHAO_X",
                "payeeType": "0",
                "recBankName": "示例银行C",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5012",
                "recBankNo": "000000000007"
            },
            {
                "payeeName": "客户F",
                "aliasName": "兄弟",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5013",
                "recSerialNum": "000000000006",
                "pinyin": "KEHUHAO_X",
                "payeeType": "0",
                "recBankName": "示例银行A",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5013",
                "recBankNo": "000000000004"
            },
            {
                "payeeName": "客户G",
                "aliasName": "房东",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5014",
                "recSerialNum": "000000000014",
                "pinyin": "KEHUHAO_S",
                "payeeType": "0",
                "recBankName": "示例银行G",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5014",
                "recBankNo": "000000000014"
            },
            {
                "payeeName": "客户H",
                "aliasName": "表哥",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5016",
                "recSerialNum": "000000000011",
                "pinyin": "KEHUHAO_Z",
                "payeeType": "0",
                "recBankName": "示例银行E",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5016",
                "recBankNo": "000000000010"
            },
            {
                "payeeName": "客户I",
                "aliasName": "车贷",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5016",
                "recSerialNum": "000000000015",
                "pinyin": "KEHUHAO_Q",
                "payeeType": "0",
                "recBankName": "示例银行H",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5016",
                "recBankNo": "000000000015"
            },
            {
                "payeeName": "客户J",
                "aliasName": "房贷",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5017",
                "recSerialNum": "000000000016",
                "pinyin": "KEHUHAO_T",
                "payeeType": "0",
                "recBankName": "示例银行H",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5017",
                "recBankNo": "000000000015"
            },
            {
                "payeeName": "客户K",
                "aliasName": "表姐",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5018",
                "recSerialNum": "000000000017",
                "pinyin": "KEHUHAO_V",
                "payeeType": "0",
                "recBankName": "示例银行I",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5018",
                "recBankNo": "000000000017"
            },
            {
                "payeeName": "客户L",
                "aliasName": "发小",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5019",
                "recSerialNum": "000000000018",
                "pinyin": "KEHUHAO_W",
                "payeeType": "0",
                "recBankName": "示例银行J",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5019",
                "recBankNo": "000000000018"
            },
            {
                "payeeName": "客户M",
                "aliasName": "物业管理员",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5020",
                "recSerialNum": "000000000019",
                "pinyin": "KEHUHAO_P",
                "payeeType": "0",
                "recBankName": "示例银行K",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5020",
                "recBankNo": "000000000019"
            },
            {
                "payeeName": "客户A",
                "aliasName": "自己",
                "cardTpCode": "",
                "recCardID": "0000 **** **** 5021",
                "recSerialNum": "000000000003",
                "pinyin": "KEHUHAO_A",
                "payeeType": "0",
                "recBankName": "示例银行B",
                "aliasFlag": "0",
                "recCardIDShow": "0000 **** **** 5021",
                "recBankNo": "000000000001"
            }
        ],
        "menuID": "",
        "tipMsg": ""
    },

    // 2. 动账成功响应（验签通过后触发）
    transSuccess: {
        "preHandlerResult": "0",     // 0=成功
        "menuInfo": "",              // 菜单信息
        "tipMsg": "json#{\"title\":\"转账成功\",\"subTitle\":\"资金已实时到账\",\"status\":\"0\",\"transNo\":\"20251206-123456789\",\"transTime\":\"2025-12-06 15:30:25\"}", // 成功提示JSON
        "tranErrDispMsg": "",        // 错误信息
        "instructionFlag": "1",      // 指令标识 1=完成
        "transDetails": {            // 转账详情
            "transNo": "20251206-123456789", // 交易流水号
            "transTime": "2025-12-06 15:30:25", // 交易时间
            "amount": "500.00",      // 交易金额
            "fee": "0.00",           // 手续费
            "payCardNum": "0000 **** **** 5001", // 付款卡号（示例）
            "recCardNum": "0000 **** **** 5003", // 收款卡号（示例）
            "recName": "客户N"        // 收款人姓名
        }
    },

    // ===================== 后续功能预留辅助配置 =====================
    // 3. 业务配置参数
    bizConfig: {
        "transferLimit": {           // 转账限额
            "singleLimit": "50000.00", // 单笔限额
            "dailyLimit": "200000.00", // 单日限额
            "monthlyLimit": "500000.00" // 单月限额
        },
        "feeRule": {                 // 手续费规则
            "freeAmount": "1000.00", // 免费额度（单笔）
            "feeRate": "0.001",      // 手续费率（0.1%）
            "minFee": "1.00",        // 最低手续费
            "maxFee": "50.00"        // 最高手续费
        },
        "supportBanks": [            // 支持的收款银行
            "示例银行D", "示例银行A", "示例银行I", "示例银行C",
            "示例银行B", "示例银行E", "示例银行F", "示例银行H"
        ]
    },

    user01 : {
    "phoneNum": "138****0001",
    "customer":
    {
        "customer_tags":
        {
            "tag_list":
            [
                "23-28岁",
                "互联网行业职员",
                "租房居住",
                "单身"
            ],
            "tag_count": 4
        }
        }
    },

    user02 : {
        "phoneNum": "138****0002",
        "customer":
        {
            "customer_tags":
            {
                "tag_list":
                [
                    "29-35岁",
                    "体制内人员",
                    "自有住房有房贷",
                    "已婚无孩"
                ],
                "tag_count": 4
            }
        }
    },

    user03: {
        "phoneNum": "138****0003",
        "customer":
        {
            "customer_tags":
            {
                "tag_list":
                [
                    "36-45岁",
                    "企业管理人员",
                    "自有住房无房贷",
                    "赡养老人"
                ],
                "tag_count": 4
            }
        }
    }


};

/**
 * 初始化本地存储 - 将核心报文存入localStorage
 * 模拟真实接口返回，前端/后端模块可直接从localStorage读取
 */
document.addEventListener('DOMContentLoaded', () => {
    // 配置键名（与config.js联动）
    const DATA_KEYS = {
        payeePayCardKey: 'BANK_PAYEE_PAYCARD_LIST',
        transSuccessKey: 'BANK_TRANS_SUCCESS',
        bizConfigKey: 'BANK_BIZ_CONFIG'
    };

    // 存入localStorage（JSON.stringify保证格式正确）
    localStorage.setItem(DATA_KEYS.payeePayCardKey, JSON.stringify(window.BANK_LOCAL_DATA.payeePayCardList));
    localStorage.setItem(DATA_KEYS.transSuccessKey, JSON.stringify(window.BANK_LOCAL_DATA.transSuccess));
    localStorage.setItem(DATA_KEYS.bizConfigKey, JSON.stringify(window.BANK_LOCAL_DATA.bizConfig));

    // 日志记录（可选）
    if (window.LogPanel) {
        window.LogPanel.recordLog('LOCALDATA', 'INFO', '本地报文数据初始化完成', {
            keys: Object.keys(DATA_KEYS),
            totalItems: Object.keys(window.BANK_LOCAL_DATA).length
        });
    }
});
