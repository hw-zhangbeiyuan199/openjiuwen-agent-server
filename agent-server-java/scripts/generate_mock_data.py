# -*- coding: utf-8 -*-
"""以 resources/data/RCBM_data.json 为模板批量生成结构相同的 mock 信贷数据。

每份文件拥有唯一且内部自洽的身份与数值：
- 唯一审批单号/客户号/企业号/合同号/证件号（身份证含正确校验位）/统一社会信用代码
- 财务数值满足恒等式：家庭负债=贷款余额+弱担保；净资产=资产-负债；覆盖倍数=净资产/贷款余额；
  折算价值=0.7×市值；抵押率=主债权/认定价值；重估总价=重估单价×面积；注册资本=认缴合计；
  流水汇总=明细求和；个人/企业流水明细的账户余额链逐笔可验
- 调查/审查两套口径保持模板的"审查略高于调查"模式

用法：python scripts/generate_mock_data.py [份数(默认10)]
输出：resources/data/RCBM_data_02.json ...（模板本身不改动）
"""

import copy
import json
import random
import re
import sys
from datetime import date, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TEMPLATE_PATH = ROOT / "resources" / "data" / "RCBM_data.json"
OUT_DIR = ROOT / "resources" / "data"

BORROWERS = [
    "王建国",
    "李海涛",
    "陈志远",
    "赵文博",
    "刘俊杰",
    "杨志强",
    "周明辉",
    "吴国栋",
    "郑晓东",
    "孙立军",
]
SPOUSES = [
    "王秀兰",
    "李雅静",
    "陈慧敏",
    "赵晓芳",
    "刘丽娟",
    "杨淑华",
    "周美琳",
    "吴桂英",
    "郑丽华",
    "孙玉梅",
]
SUPERVISORS = [
    "马建国",
    "冯建华",
    "蒋卫东",
    "韩雪松",
    "曹志明",
    "谢春霞",
    "邓丽华",
    "许文龙",
    "姚立新",
    "石景山",
]
SELLERS = [
    "贺志强",
    "罗永康",
    "高远航",
    "林振华",
    "方国栋",
    "程雪梅",
    "任建军",
    "崔丽娟",
    "丁伟东",
    "贾明轩",
]
CO_PFX = [
    "华创",
    "信达",
    "智远",
    "云启",
    "数联",
    "中恒",
    "博雅",
    "天玑",
    "启明",
    "卓易",
]
SP_CO_PFX = [
    "广源",
    "宏泰",
    "悦丰",
    "瑞祥",
    "恒通",
    "佳信",
    "隆昌",
    "永辉",
    "兴达",
    "百顺",
]
OTHER_CO_PFX = [
    "融科",
    "安泰",
    "汇智",
    "朗新",
    "视通",
    "易联",
    "睿悦",
    "速腾",
    "正元",
    "立达",
]
PLEDgee_PFX = [
    "鼎锋",
    "瑞华",
    "恒瑞",
    "景林",
    "盛世",
    "华融",
    "东方",
    "中盛",
    "金汇",
    "泰康",
]
COMMUNITIES = [
    "望京西园",
    "世纪城",
    "太阳宫花园",
    "融科橄榄城",
    "华贸城",
    "橡树湾",
    "金地格林小镇",
    "首开国风美唐",
    "保利垄上",
    "远洋天地",
]
DISTRICTS = [
    "朝阳区",
    "海淀区",
    "丰台区",
    "东城区",
    "西城区",
    "大兴区",
    "昌平区",
    "通州区",
]
OFFICE_PARKS = [
    "望京科技园",
    "上地信息产业园",
    "亦庄科创园",
    "中关村软件园",
    "电子城科技园",
    "东升科技园",
    "嘉铭产业园",
    "金隅创意园",
    "德胜产业园",
    "骏华商务园",
]
BANKS_PERSONAL = "中国农业银行"

ID_WEIGHTS = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2]
ID_CHECK = "10X98765432"
USCC_REGION = "91110105"


def gen_id(rng, year_lo, year_hi):
    body = (
        "110101"
        + f"{rng.randint(year_lo, year_hi)}{rng.randint(1, 12):02d}{rng.randint(1, 28):02d}"
        + f"{rng.randint(1, 999):03d}"
    )
    total = sum(int(c) * w for c, w in zip(body, ID_WEIGHTS))
    return body + ID_CHECK[total % 11]


def gen_uscc(rng):
    alphabet = "0123456789ABCDEFGHJKLMNPQRTUVWXY"
    return (
        USCC_REGION
        + "".join(rng.choice(alphabet) for _ in range(9))
        + rng.choice("0123456789X")
    )


def rand_digits(rng, n, prefix=""):
    return prefix + "".join(str(rng.randint(0, 9)) for _ in range(n))


def norm_num(x):
    if isinstance(x, float) and x == int(x):
        return int(x)
    return x


def rint(rng, lo, hi):
    return rng.randint(lo, hi)


def rmoney(rng, lo, hi, granularity=1000):
    return rint(rng, lo // granularity, hi // granularity) * granularity


def pset(obj, path, value):
    cur = obj
    segs = path.split(".")
    for s in segs[:-1]:
        cur = cur[int(s)] if s.isdigit() else cur[s]
    last = segs[-1]
    if last.isdigit():
        cur[int(last)] = value
    else:
        cur[last] = value


def replace_strings(node, repl):
    if not repl:
        return node
    pattern = re.compile(
        "|".join(re.escape(k) for k in sorted(repl, key=len, reverse=True))
    )

    def sub(s):
        return pattern.sub(lambda m: repl[m.group(0)], s)

    def walk(v):
        if isinstance(v, dict):
            return {k: walk(x) for k, x in v.items()}
        if isinstance(v, list):
            return [walk(x) for x in v]
        if isinstance(v, str):
            return sub(v)
        return v

    return walk(node)


def build_personal_flow(
    rng, approval_no, company, salary, bonus, mortgage, personal_acct
):
    txns = [
        ("2026-05-15", "工资", company, BANKS_PERSONAL, "代发工资", salary),
        (
            "2026-05-11",
            "转账",
            None,
            "中国工商银行",
            "家庭生活费",
            -rint(rng, 5, 9) * 1000,
        ),
        (
            "2026-05-09",
            "消费",
            "红星美凯龙",
            "银联",
            "装修材料",
            -rint(rng, 4, 7) * 1000,
        ),
        (
            "2026-05-08",
            "房贷还款",
            "中国农业银行",
            "中国农业银行",
            "住房贷款还款",
            -mortgage,
        ),
        ("2026-05-04", "奖金", company, "中国农业银行", "项目奖金", bonus),
        (
            "2026-04-30",
            "餐饮消费",
            "大董烤鸭",
            "银联",
            "餐厅消费",
            -rint(rng, 15, 30) * 100,
        ),
        ("2026-04-25", "工资", company, BANKS_PERSONAL, "代发工资", salary),
        (
            "2026-04-19",
            "健身支出",
            "威尔士健身",
            "银联",
            "健身年卡",
            -rint(rng, 20, 40) * 100,
        ),
        (
            "2026-04-15",
            "房贷还款",
            "中国农业银行",
            "中国农业银行",
            "住房贷款还款",
            -mortgage,
        ),
        (
            "2026-04-10",
            "消费",
            "春秋旅游",
            "银联",
            "旅游支出",
            -rint(rng, 50, 120) * 100,
        ),
        (
            "2026-04-05",
            "理财收益",
            "中国农业银行",
            "中国农业银行",
            "理财产品收益",
            rint(rng, 6, 12) * 1000,
        ),
        ("2026-03-28", "工资", company, BANKS_PERSONAL, "代发工资", salary),
        (
            "2026-03-24",
            "话费",
            "中国移动",
            "银联",
            "手机话费充值",
            -rint(rng, 8, 20) * 100,
        ),
        (
            "2026-03-20",
            "房贷还款",
            "中国农业银行",
            "中国农业银行",
            "住房贷款还款",
            -mortgage,
        ),
        ("2026-03-15", "工资", company, BANKS_PERSONAL, "代发工资", salary),
    ]
    flow = list(reversed(txns))  # 时间正序
    for i, t in enumerate(flow):
        if t[2] is None:
            flow[i] = (t[0], t[1], "@SPOUSE@", t[3], t[4], t[5])
    delta = sum(t[5] for t in flow)
    final = rint(rng, 120, 200) * 1000
    start = final - delta
    start = max(start - start % 500, 60000)
    balances = []
    bal = start
    for t in flow:
        bal += t[5]
        balances.append(bal)
    rows = []
    for (d, summary, counterpart, org, note, amount), bal_after in zip(flow, balances):
        rows.append(
            {
                "账户余额": bal_after,
                "授信申请编号": approval_no,
                "交易日期": d,
                "updated_at": "2026-05-27 00:28:12",
                "摘要": summary,
                "created_at": "2026-05-27 00:28:12",
                "交易对手名称": counterpart,
                "交易对手机构": org,
                "交易附言": note,
                "交易金额": amount,
                "流水父id": 4,
                "持卡人账号": personal_acct,
            }
        )
    rows.reverse()  # 模板明细为新→旧排序
    return rows


def build_corp_flow(rng, approval_no, headcount, office_park, corp_acct):
    wages = headcount * 3000
    rent = rint(rng, 45, 60) * 1000
    txns = [
        (
            "2026-05-20",
            "销售收入",
            "中兴通讯",
            "中国工商银行",
            "软件销售款",
            rint(rng, 45, 70) * 10000,
        ),
        ("2026-05-18", "工资支出", "批量代发", "中国银行", "员工工资", -wages),
        (
            "2026-05-15",
            "采购支出",
            "是德科技",
            "中国建设银行",
            "测试设备",
            -rint(rng, 85, 110) * 1000,
        ),
        (
            "2026-05-10",
            "服务收入",
            "新浪微博",
            "中国农业银行",
            "技术服务费",
            rint(rng, 30, 45) * 10000,
        ),
        ("2026-05-08", "房租支出", office_park, "中国银行", "办公室租金", -rent),
        (
            "2026-05-05",
            "水电费",
            "北京电力公司",
            "银联",
            "水电费支出",
            -rint(rng, 28, 40) * 1000,
        ),
        (
            "2026-04-25",
            "销售收入",
            "搜狐公司",
            "中国工商银行",
            "软件销售款",
            rint(rng, 35, 55) * 10000,
        ),
        ("2026-04-20", "工资支出", "批量代发", "中国银行", "员工工资", -wages),
        (
            "2026-04-15",
            "采购支出",
            "JetBrains",
            "银联",
            "开发工具",
            -rint(rng, 80, 95) * 1000,
        ),
        (
            "2026-04-10",
            "服务收入",
            "B站",
            "中国建设银行",
            "技术服务费",
            rint(rng, 25, 40) * 10000,
        ),
        ("2026-04-05", "房租支出", office_park, "中国银行", "办公室租金", -rent),
        (
            "2026-04-02",
            "税费支出",
            "北京税务局",
            "银联",
            "增值税",
            -rint(rng, 38, 46) * 1000,
        ),
    ]
    flow = list(reversed(txns))
    delta = sum(t[5] for t in flow)
    final = rint(rng, 260, 340) * 10000
    start = max(final - delta - (final - delta) % 500, 1500000)
    balances = []
    bal = start
    for t in flow:
        bal += t[5]
        balances.append(bal)
    rows = []
    for (d, summary, counterpart, org, note, amount), bal_after in zip(flow, balances):
        rows.append(
            {
                "账户余额": bal_after,
                "授信申请编号": approval_no,
                "交易日期": d,
                "updated_at": "2026-05-27 00:28:12",
                "摘要": summary,
                "created_at": "2026-05-27 00:28:12",
                "交易对手名称": counterpart,
                "交易对手机构": org,
                "交易附言": note,
                "交易金额": amount,
                "流水父ID": 4,
            }
        )
    rows.reverse()  # 模板明细为新→旧排序
    return rows


def make_variant(template, i):
    rng = random.Random(20261118 + i)

    borrower = BORROWERS[i % len(BORROWERS)]
    spouse = SPOUSES[i % len(SPOUSES)]
    supervisor = SUPERVISORS[i % len(SUPERVISORS)]
    seller = SELLERS[i % len(SELLERS)]
    company = f"北京{CO_PFX[i % len(CO_PFX)]}科技有限公司"
    spouse_co = f"北京{SP_CO_PFX[i % len(SP_CO_PFX)]}商贸有限公司"
    other_co = f"北京{OTHER_CO_PFX[i % len(OTHER_CO_PFX)]}数据服务有限公司"
    pledgee_co = f"北京{PLEDgee_PFX[i % len(PLEDgee_PFX)]}投资管理有限公司"

    approval_no = f"AP{1776160315517 + i * 137 + 11}"
    borrower_id = gen_id(rng, 1975, 1989)
    spouse_id = gen_id(rng, 1978, 1992)
    supervisor_id = gen_id(rng, 1980, 1992)
    credit_base_id = gen_id(
        rng, 1985, 1995
    )  # 模板中授信基础信息证件号与当事人不一致的既有模式
    uscc = gen_uscc(rng)
    uscc2 = gen_uscc(rng)
    cus = f"CUS2026{rand_digits(rng, 4)}"
    ent = f"ENT2026{rand_digits(rng, 4)}"
    ctr = f"CTR2026{rand_digits(rng, 4)}"
    col = f"COL2026{rand_digits(rng, 4)}"
    qry = f"QRY2026{rand_digits(rng, 4)}"
    pcr = f"PCR2026{rand_digits(rng, 4)}"
    ecr = f"ECR2026{rand_digits(rng, 4)}"
    cert1 = f"CERT2026{rand_digits(rng, 4)}"
    cert2 = f"CERT2026{rand_digits(rng, 4)}"
    personal_acct = rand_digits(rng, 10, "622848")
    corp_acct = rand_digits(rng, 10, "401")
    seller_acct = rand_digits(rng, 10, "622202")
    wx_acct = "wx" + rand_digits(rng, 10)
    zfb_acct = "zfb" + rand_digits(rng, 10)
    phone = rand_digits(rng, 8, rng.choice(["138", "136", "137", "159", "186"]))
    tel = "010-" + rand_digits(rng, 8)

    community = COMMUNITIES[i % len(COMMUNITIES)]
    asset_district = DISTRICTS[i % len(DISTRICTS)]
    home_district = DISTRICTS[(i + 3) % len(DISTRICTS)]
    office_district = DISTRICTS[(i + 5) % len(DISTRICTS)]
    office_park = OFFICE_PARKS[i % len(OFFICE_PARKS)]
    b_no, u_no, r_no = (
        rint(rng, 1, 12),
        rint(rng, 1, 6),
        rint(rng, 1, 4) * 100 + rint(rng, 1, 9),
    )
    house_addr = f"北京市{asset_district}{community}{b_no}号楼{u_no}单元{r_no}室"
    unit_no = f"{b_no}-{u_no}-{r_no}"
    home_addr = f"北京市{home_district}{community}三区"
    huji_addr = f"北京市{home_district}{community}街道"
    office_addr = f"北京市{office_district}{office_park}A座"

    found = date(2015 + i % 5, rint(rng, 1, 12), rint(rng, 1, 28))
    expire = found + timedelta(days=20 * 365 - 1)
    build_year = 2015 + (i % 4)
    build_date = f"{build_year}-{rint(rng, 1, 12):02d}-{rint(rng, 1, 28):02d}"
    reg_date = (date(build_year + 1, rint(rng, 1, 12), rint(rng, 1, 28))).isoformat()
    marry = date(2005 + i % 8, rint(rng, 1, 12), rint(rng, 1, 28))
    change_date = (found + timedelta(days=rint(rng, 365, 1100))).isoformat()
    other_co_date = (date(2020, 8, 15) + timedelta(days=i * 47)).isoformat()
    birth = borrower_id[6:14]
    birth_date = f"{birth[:4]}-{birth[4:6]}-{birth[6:]}"
    age = 2026 - int(birth[:4])

    # 财务画像（内部自洽）
    salary = rmoney(rng, 28000, 55000, 500)
    bonus = round(salary * 0.3 / 100) * 100
    mortgage = rint(rng, 12, 26) * 1000
    loan = rint(rng, 140, 240) * 10000
    loan_r = loan - rint(rng, 10, 30) * 1000
    weak = rint(rng, 30, 90) * 10000
    weak_r = weak + rint(rng, 1, 3) * 10000
    debt = loan + weak
    debt_r = loan_r + weak_r
    card_avg = rint(rng, 50, 150) * 1000
    card_avg_r = card_avg + 2000

    area = round(rng.uniform(89, 180), 1)
    unit_price = rint(rng, 60, 95) * 1000
    market = round(area * unit_price / 10000) * 10000
    market_r = round(market * 1.01 / 10000) * 10000
    converted = market * 7 // 10  # 市值为万元整数倍，×0.7 精确整数，保持恒等式
    appraised = round(market * 0.98 / 10000) * 10000
    online_unit = round(market / area)
    offline_unit = round(appraised / area)
    re_unit = offline_unit + rint(rng, 8, 15) * 100
    re_total = round(re_unit * area / 100) * 100
    principal = round(market * rng.uniform(0.5, 0.68) / 100000) * 100000
    rate = round(principal / appraised, 2)
    net_asset = market - debt
    coverage = round(net_asset / loan, 2)
    net_asset_r = market_r - debt_r
    coverage_r = round(net_asset_r / loan, 2)

    bf_in = rint(rng, 95, 160) * 1000
    bf_out = rint(rng, 40, 60) * 1000
    sf_in = rint(rng, 40, 80) * 1000
    sf_out = sf_in - rint(rng, 10, 30) * 1000
    sum_in = bf_in + sf_in
    sum_out = bf_out + sf_out
    sum_net = sum_in - sum_out
    bfr_in = round(bf_in * 1.03, 2)
    bfr_out = round(bf_out * 1.03, 2)
    sum_in_r = round(bfr_in + sf_in, 2)
    sum_out_r = round(bfr_out + sf_out, 2)
    sum_net_r = round(sum_in_r - sum_out_r, 2)

    headcount = rint(rng, 25, 120)
    revenue = rint(rng, 120, 600) * 100000
    total_assets = round(revenue * rng.uniform(1.2, 1.8) / 100000) * 100000
    c1 = rint(rng, 200, 600) * 10000
    ratio = rng.choice([0.2, 0.25, 0.3, 0.4, 0.5])
    c2 = round(c1 * (1 - ratio) / ratio / 10000) * 10000
    capsum = c1 + c2
    ratio = round(c1 / capsum, 2)
    total_credit = rint(rng, 15, 30) * 1000000
    exposure = round(total_credit * 0.6 / 100000) * 100000
    low_total = round(total_credit * 0.52 / 100000) * 100000
    low_bal = round(total_credit * 0.36 / 100000) * 100000
    ent_weak = rint(rng, 30, 80) * 100000
    ent_total = exposure + ent_weak - rint(rng, 0, 50) * 100000
    other_co_cap = rint(rng, 300, 800) * 10000
    pledge_shares = round(c1 * 0.4 / 10000) * 10000

    pay_base = rint(rng, 25, 38) * 1000
    pay_base2 = pay_base + 1000
    pay_actual = pay_base2 + 500
    emp_avg = headcount + rint(rng, 3, 10)
    social_months = rint(rng, 48, 84)
    insur_months = rint(rng, 12, 48)
    sim = round(rng.uniform(0.92, 0.99), 2)
    score = rint(rng, 705, 760)
    score_lo, score_hi = score - 30, score + 40
    score_mid = (score_lo + score_hi) / 2

    data = copy.deepcopy(template)

    repl = {
        "AP1776160315517": approval_no,
        "张三": borrower,
        "李四": spouse,
        "王五": supervisor,
        "周九": seller,
        "110101198501011234": borrower_id,
        "110101198703055678": spouse_id,
        "110101198203055678": supervisor_id,
        "11010119900307663X": credit_base_id,
        "北京科技创新有限公司": company,
        "北京商贸有限公司": spouse_co,
        "北京数据服务有限公司": other_co,
        "北京投资管理有限公司": pledgee_co,
        "91110105MA00ABC123": uscc,
        "91110105MA00DEF456": uscc2,
        "CUS20260014": cus,
        "ENT20260014": ent,
        "CTR20260014": ctr,
        "COL20260014": col,
        "QRY20260014": qry,
        "PCR20260014": pcr,
        "ECR20260014": ecr,
        "CERT20260041": cert1,
        "CERT20260042": cert2,
        "61310909-3320": f"6131090{i % 10}-{rand_digits(rng, 4)}",
        "13800138001": phone,
        "010-12345678": tel,
        "北京市海淀区中关村软件园3号楼1单元801室": house_addr,
        "中关村软件园": community,
        "北京市朝阳区望京西园四区": home_addr,
        "北京市朝阳区望京街道": huji_addr,
        "北京市朝阳区望京科技园A座": office_addr,
        "北京市海淀区房屋管理局": f"北京市{asset_district}房屋管理局",
        "北京市朝阳区民政局": f"北京市{home_district}民政局",
        "北京市工商行政管理局朝阳分局": f"北京市工商行政管理局{office_district}分局",
        "2018-05-10": found.isoformat(),
        "2038-05-09": expire.isoformat(),
        "2017-06-30": build_date,
        "2018-02-15": reg_date,
        "2010-05-20": marry.isoformat(),
        "2020-06-15": change_date,
        "2020-08-15": other_co_date,
        "1985-01-01": birth_date,
        "京房权证海字第2018003456号": f"京房权证{asset_district[2]}字第{reg_date[:4]}{rand_digits(rng, 7)}号",
        "J110105201000123": f"J110105{marry.year}{rand_digits(rng, 6)}",
        "110105012345678": "110105" + rand_digits(rng, 9),
        "110105098765432": "110105" + rand_digits(rng, 9),
        "1101052023050001": "1101052023" + rand_digits(rng, 5),
        "6228481234567890": personal_acct,
        "4011234567893": corp_acct,
        "6222024444555566": seller_acct,
        "wx1234567893": wx_acct,
        "zfb1234567893": zfb_acct,
        "3-1-801": unit_no,
    }
    data = replace_strings(data, repl)

    patches = {
        # 调查口径
        "贷款业务信息.授信申请信息.家庭流水调查信息.家庭流水汇总调查信息.月均流人合计": sum_in,
        "贷款业务信息.授信申请信息.家庭流水调查信息.家庭流水汇总调查信息.月均净流入合计": sum_net,
        "贷款业务信息.授信申请信息.家庭流水调查信息.家庭流水汇总调查信息.流水流人总额合计": sum_in
        * 12,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.0.月均流人": bf_in,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.0.月均流出": bf_out,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.0.流水流入总额": bf_in
        * 12,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.0.流水流出总额": bf_out
        * 12,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.1.月均流人": sf_in,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.1.月均流出": sf_out,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.1.流水流入总额": sf_in
        * 12,
        "贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.1.流水流出总额": sf_out
        * 12,
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.家庭净资产": net_asset,
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.资产价值合计": market,
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.家庭净资产覆盖倍数": coverage,
        "贷款业务信息.授信申请信息.家庭资产调查信息.资产明细信息.0.市场价值": market,
        "贷款业务信息.授信申请信息.家庭资产调查信息.资产明细信息.0.折算后价值": converted,
        "贷款业务信息.授信申请信息.家庭负债情况调查信息.信用卡近6个月平均使用额度": card_avg,
        "贷款业务信息.授信申请信息.家庭负债情况调查信息.家庭负债合计": debt,
        "贷款业务信息.授信申请信息.家庭负债情况调查信息.贷款余额": loan,
        "贷款业务信息.授信申请信息.家庭负债情况调查信息.家庭弱担保负债合计": weak,
        "贷款业务信息.授信申请信息.家庭负债情况调查信息.弱担保贷款余额": weak,
        # 审查口径
        "贷款业务信息.授信申请信息.家庭流水审查信息.家庭流水审查汇总信息.月均流人合计": norm_num(
            sum_in_r
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.家庭流水审查汇总信息.月均净流入合计": norm_num(
            sum_net_r
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.家庭流水审查汇总信息.流水流人总额合计": round(
            sum_in_r * 12
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.流水明细信息.0.月均流人": norm_num(
            bfr_in
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.流水明细信息.0.月均流出": norm_num(
            bfr_out
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.流水明细信息.0.流水流入总额": round(
            bfr_in * 12
        ),
        "贷款业务信息.授信申请信息.家庭流水审查信息.流水明细信息.0.流水流出总额": round(
            bfr_out * 12
        ),
        "贷款业务信息.授信申请信息.家庭资产审查信息.家庭资产审查汇总信息.家庭净资产": net_asset_r,
        "贷款业务信息.授信申请信息.家庭资产审查信息.家庭资产审查汇总信息.资产价值合计": market_r,
        "贷款业务信息.授信申请信息.家庭资产审查信息.家庭资产审查汇总信息.家庭净资产覆盖倍数": coverage_r,
        "贷款业务信息.授信申请信息.家庭资产审查信息.资产明细表.0.market_value": market,
        "贷款业务信息.授信申请信息.家庭资产审查信息.资产明细表.0.converted_value": converted,
        "贷款业务信息.授信申请信息.家庭负债情况审查信息.信用卡近6个月平均使用额度": card_avg_r,
        "贷款业务信息.授信申请信息.家庭负债情况审查信息.家庭负债合计": debt_r,
        "贷款业务信息.授信申请信息.家庭负债情况审查信息.贷款余额": loan_r,
        "贷款业务信息.授信申请信息.家庭负债情况审查信息.家庭弱担保负债合计": weak_r,
        "贷款业务信息.授信申请信息.家庭负债情况审查信息.弱担保贷款余额": weak_r,
        # 当事人
        "贷款当事人信息.贷款当事人基础信息.年龄": age,
        # 经营企业
        "经营企业信息.经营企业基础信息.员工人数": headcount,
        "经营企业信息.经营企业基础信息.年销售/营业收人": revenue,
        "经营企业信息.经营企业基础信息.经营实体总资产": total_assets,
        "经营企业信息.经营企业基础信息.持股比例": ratio,
        # 担保
        "担保信息.抵押物信息.0.认定价值": appraised,
        "担保信息.抵押物信息.0.楼龄": 2026 - build_year,
        "担保信息.抵押物信息.0.担保主债权": principal,
        "担保信息.抵押物信息.0.最新重估认定单价": re_unit,
        "担保信息.抵押物信息.0.最新重估认定总价": re_total,
        "担保信息.抵押物信息.0.线上评估单价": online_unit,
        "担保信息.抵押物信息.0.线上评估总价值": market,
        "担保信息.抵押物信息.0.线下评估单价": offline_unit,
        "担保信息.抵押物信息.0.线下评估总价值": appraised,
        "担保信息.抵押物信息.0.建筑面积": area,
        "担保信息.抵押物信息.0.抵押率": rate,
        "担保信息.保证担保信息.0.担保金额": principal,
        # 工商
        "工商信息.工商基本信息.注册资本(万元)": capsum,
        "工商信息.股东信息.0.出资比例": ratio,
        "工商信息.股东信息.0.实缴出资额(万元)": c1,
        "工商信息.股东信息.0.认缴出资额(万元)": c1,
        "工商信息.股东信息.1.出资比例": round(1 - ratio, 2),
        "工商信息.股东信息.1.实缴出资额(万元)": c2,
        "工商信息.股东信息.1.认缴出资额(万元)": c2,
        "工商信息.法定代表人其他公司任职.0.注册资本(万元)": other_co_cap,
        "工商信息.股权出质信息.0.出质股权数": pledge_shares,
        # 信用
        "信用信息.个人信用信息.个人信用加工变量.信用卡近6个月逾期次数": 0,
        "信用信息.个人信用信息.个人信用加工变量.贷款近24个月逾期次数": rint(rng, 0, 2),
        "信用信息.个人信用信息.个人信用加工变量.贷款近6个月逾期次数": 0,
        "信用信息.个人信用信息.个人信用加工变量.信用卡近1个月查询次数": rint(rng, 0, 2),
        "信用信息.个人信用信息.个人信用加工变量.信用卡近6个月查询次数": rint(rng, 2, 5),
        "信用信息.个人信用信息.个人信用加工变量.贷款近12个月查询次数": rint(rng, 6, 12),
        "信用信息.个人信用信息.个人信用加工变量.贷款近3个月查询次数": rint(rng, 2, 4),
        "信用信息.个人信用信息.个人信用加工变量.信用卡近24个月逾期次数": rint(
            rng, 0, 3
        ),
        "信用信息.个人信用信息.个人信用加工变量.信用卡近3个月查询次数": rint(rng, 1, 3),
        "信用信息.个人信用信息.个人信用加工变量.信用卡近12个月查询次数": rint(
            rng, 4, 8
        ),
        "信用信息.个人信用信息.个人信用加工变量.贷款近1个月查询次数": rint(rng, 0, 2),
        "信用信息.个人信用信息.个人信用加工变量.贷款近6个月查询次数": rint(rng, 3, 6),
        "信用信息.企业信用信息.企业信用加工变量.企业征信近12个月查询次数": rint(
            rng, 5, 9
        ),
        "信用信息.企业信用信息.企业信用加工变量.企业征信近6个月查询次数": rint(
            rng, 2, 4
        ),
        "信用信息.企业信用信息.企业信用加工变量.企业抵押负债": low_total,
        "信用信息.企业信用信息.企业信用加工变量.企业总负债": ent_total,
        "信用信息.企业信用信息.企业信用加工变量.企业弱担保负债": ent_weak,
        # 行内
        "行内信息.代发工资信息.代发工资.个人近12个月月均代发金额": round(
            salary * 0.925 / 100
        )
        * 100,
        "行内信息.代发工资信息.代发工资.个人当月代发金额": salary,
        "行内信息.关联企业信息.对公授信信息.0.总低风险额度": low_total,
        "行内信息.关联企业信息.对公授信信息.0.敬口余额": exposure,
        "行内信息.关联企业信息.对公授信信息.0.实际出资金额": c1,
        "行内信息.关联企业信息.对公授信信息.0.低风险余额": low_bal,
        "行内信息.关联企业信息.对公授信信息.0.实际出资比例": ratio,
        "行内信息.关联企业信息.对公授信信息.0.总口额度": total_credit,
        # 行外
        "行外信息.单位纳税情况和员工情况查询.连续缴费月数核验.连续缴费月数": social_months,
        "行外信息.单位纳税情况和员工情况查询.工作单位核验.工作单位核验相似度": sim,
        "行外信息.单位纳税情况和员工情况查询.单位纳税情况和员工情况查询.近6期单位员工平均缴费基数": pay_base,
        "行外信息.单位纳税情况和员工情况查询.单位纳税情况和员工情况查询.近6期单位平均员工人数": emp_avg,
        "行外信息.单位纳税情况和员工情况查询.单位纳税情况和员工情况查询.近6期单位平均实缴金额": pay_actual,
        "行外信息.单位纳税情况和员工情况查询.单位纳税情况和员工情况查询.近6期单位平均缴费基数": pay_base2,
        "行外信息.单位纳税情况和员工情况查询.单位纳税情况和员工情况查询.近1期单位参保时长": insur_months,
        "行外信息.金宝信个人模型评分C社保.区间左值": score_lo,
        "行外信息.金宝信个人模型评分C社保.区间右值": score_hi,
        "行外信息.金宝信个人模型评分C社保.评分": score,
        "行外信息.金宝信个人模型评分C社保.区间均值": norm_num(score_mid),
        # 影像
        "影像资料提取信息.房产评估报告.房产评估报告.建筑面积": area,
        "影像资料提取信息.房产评估报告.房产评估报告.楼层": f"{rint(rng, 3, 28)}层",
        "影像资料提取信息.房产评估报告.房产评估报告.建成时间": str(build_year),
        "影像资料提取信息.个人证书证明.房产证.面积": area,
    }
    for path, value in patches.items():
        pset(data, path, value)

    # 组合文案（含金额/地址/期限）
    pset(
        data,
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.资产情况说明",
        f"家庭资产主要包括{asset_district}{community}房产一套,价值{market // 10000}万元,负债{debt // 10000}万元",
    )
    pset(
        data,
        "贷款业务信息.授信申请信息.家庭资产审查信息.家庭资产审查汇总信息.资产情况说明",
        f"经审查确认,家庭资产主要为{asset_district}房产,价值{market_r // 10000}万元",
    )
    pset(data, "工商信息.变更信息.0.变更前内容", f"注册资本:{capsum // 20000}万元")
    pset(data, "工商信息.变更信息.0.变更后内容", f"注册资本:{capsum // 10000}万元")
    pset(
        data,
        "行外信息.单位纳税情况和员工情况查询.连续缴费月数核验.查询结果",
        f"连续缴纳社保{social_months}个月,公积金{max(social_months - 12, 12)}个月",
    )
    pset(
        data,
        "影像资料提取信息.贸易合同信息.贸易合同信息.采购商品信息",
        f"{asset_district}{community}{b_no}号楼{u_no}单元{r_no}室,建筑面积{area:.2f}平方米",
    )

    # 流水明细重建（余额链逐笔自洽，新→旧排序）
    personal_rows = build_personal_flow(
        rng, approval_no, company, salary, bonus, mortgage, personal_acct
    )
    for row in personal_rows:
        if row["交易对手名称"] == "@SPOUSE@":
            row["交易对手名称"] = spouse
    pset(data, "影像资料提取信息.个人银行流水信息.个人银行流水明细", personal_rows)
    corp_rows = build_corp_flow(rng, approval_no, headcount, office_park, corp_acct)
    pset(data, "影像资料提取信息.企业银行流水信息.企业银行流水明细", corp_rows)

    return data, approval_no


def validate(data, template):
    assert list(data.keys()) == list(template.keys()), "顶层主题结构必须与模板一致"

    def g(path):
        cur = data
        for s in path.split("."):
            cur = cur[int(s)] if s.isdigit() else cur[s]
        return cur

    loan = g("贷款业务信息.授信申请信息.家庭负债情况调查信息.贷款余额")
    weak = g("贷款业务信息.授信申请信息.家庭负债情况调查信息.弱担保贷款余额")
    debt = g("贷款业务信息.授信申请信息.家庭负债情况调查信息.家庭负债合计")
    assert debt == loan + weak, f"负债恒等式失败: {debt} != {loan}+{weak}"
    assets = g(
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.资产价值合计"
    )
    net = g(
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.家庭净资产"
    )
    cov = g(
        "贷款业务信息.授信申请信息.家庭资产调查信息.家庭资产汇总调查信息.家庭净资产覆盖倍数"
    )
    assert net == assets - debt, "净资产恒等式失败"
    assert abs(cov - net / loan) < 0.03, "覆盖倍数恒等式失败"
    market = g("贷款业务信息.授信申请信息.家庭资产调查信息.资产明细信息.0.市场价值")
    converted = g(
        "贷款业务信息.授信申请信息.家庭资产调查信息.资产明细信息.0.折算后价值"
    )
    assert abs(converted - market * 0.7) < 100, "折算恒等式失败"
    principal = g("担保信息.抵押物信息.0.担保主债权")
    appraised = g("担保信息.抵押物信息.0.认定价值")
    rate = g("担保信息.抵押物信息.0.抵押率")
    assert abs(rate - principal / appraised) < 0.01, "抵押率恒等式失败"
    re_unit = g("担保信息.抵押物信息.0.最新重估认定单价")
    re_total = g("担保信息.抵押物信息.0.最新重估认定总价")
    area = g("担保信息.抵押物信息.0.建筑面积")
    assert abs(re_total - re_unit * area) < 200, "重估总价恒等式失败"
    capsum = g("工商信息.工商基本信息.注册资本(万元)")
    c1 = g("工商信息.股东信息.0.认缴出资额(万元)")
    c2 = g("工商信息.股东信息.1.认缴出资额(万元)")
    assert capsum == c1 + c2, "注册资本恒等式失败"
    sum_in = g(
        "贷款业务信息.授信申请信息.家庭流水调查信息.家庭流水汇总调查信息.月均流人合计"
    )
    bf_in = g("贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.0.月均流人")
    sf_in = g("贷款业务信息.授信申请信息.家庭流水调查信息.流水明细信息.1.月均流人")
    assert sum_in == bf_in + sf_in, "流水汇总恒等式失败"

    for detail_path in (
        "影像资料提取信息.个人银行流水信息.个人银行流水明细",
        "影像资料提取信息.企业银行流水信息.企业银行流水明细",
    ):
        rows = g(detail_path)
        for newer, older in zip(rows, rows[1:]):
            assert newer["账户余额"] - newer["交易金额"] == older["账户余额"], (
                f"{detail_path} 余额链断裂 @ {newer['交易日期']}"
            )
        assert all(r["账户余额"] > 0 for r in rows), "余额必须为正"

    text = json.dumps(data, ensure_ascii=False)
    for stale in (
        "张三",
        "李四",
        "王五",
        "AP1776160315517",
        "91110105MA00ABC123",
        "北京科技创新有限公司",
        "110101198501011234",
    ):
        assert stale not in text, f"残留模板标识: {stale}"


def main():
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 10
    template = json.loads(TEMPLATE_PATH.read_text(encoding="utf-8"))
    approvals = []
    for i in range(count):
        data, approval_no = make_variant(template, i)
        validate(data, template)
        out = OUT_DIR / f"RCBM_data_{i + 2:02d}.json"
        out.write_text(
            json.dumps(data, ensure_ascii=False, indent="\t") + "\n", encoding="utf-8"
        )
        approvals.append((out.name, approval_no))
        print(
            f"[OK] {out.name}  approvalNo={approval_no}  "
            f"客户={data['贷款当事人信息']['贷款当事人基础信息']['客户名称']}  "
            f"企业={data['经营企业信息']['经营企业基础信息']['企业名称']}"
        )
    assert len({a for _, a in approvals}) == count, "审批单号必须唯一"
    print(f"\n共生成 {count} 份，全部通过结构与数值自洽校验（模板未改动）")


if __name__ == "__main__":
    main()
