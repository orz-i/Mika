#!/usr/bin/env python3
"""逐个验证候选维度名:同一个 orderNo,只建一单,打完所有候选。

背景:维度接口 `dimension/list/<dim>` 的 dim 取值在主包里只有一个模板,真正的名字
散落在详情页的懒加载分包里(96 个 chunk 里 19 处 `extractType:"…"`)。这份名单是从
源码里挖出来的候选,只有 3 个上过真机。这个脚本把它们全打一遍,把「返回了数据」和
「data:null」分开——后者既可能是这家企业没有该维度,也可能是名字根本不存在,所以
还要看 code 和 msg。

用法:
    python tools/verify_dims.py --token-file token.txt --business-id v3r2xik2nNx \
        --name '阿里巴巴（中国）有限公司'
"""

import argparse
import json
import sys

from replay import ENVS, Client


def make_args(token_file, business_id, name):
    class A:
        pass

    a = A()
    a.env = "prod"
    a.uuid = "fda89b8d-0a73-4f7c-846d-a5d39e4efcaa"
    a.token = open(token_file, encoding="utf-8").read().strip()
    a.basic = None
    a.brand = "OnePlus"
    a.model = "PLK110"
    a.verbose = False
    return a


# 已实测通过的三个 + 从 H5 详情页分包里挖出来的候选
CANDIDATES = [
    # 已实测通过
    ("shareHolderGs", "股东"),
    ("companyExecutive", "主要人员"),
    ("recentNews", "动态"),
    ("newsEventV2", "新闻事件"),
    ("companyAr", "企业年报"),
    ("managementBidNotice", "中标公告"),
    ("actualController", "实际控制人"),
    ("beneficiary", "最终受益人"),
    ("headOffice", "分支机构"),
    # 从 basic-info/count 的键名推出来的（去掉 Count 后缀）
    ("propertyTm", "商标"),
    ("propertyPatent", "专利"),
    ("judgement", "裁判文书"),
    ("sfaj", "司法案件"),
    ("courtNotice", "法院公告"),
    ("court", "法院"),
    ("courtLian", "法院关联"),
    ("deliveryNotice", "送达公告"),
    ("propertyCopyright", "著作权"),
    ("propertyCopyrightSoftware", "软件著作权"),
    ("propertyStandardGroup", "团体标准"),
    ("propertyIcp", "ICP备案"),
    ("propertyApp", "App应用"),
    ("appAndMiniprogram", "小程序"),
    ("job", "招聘"),
    ("companyInvest", "对外投资"),
    ("companyInvestDirect", "直接投资"),
    ("companyInvestPenetration", "投资穿透"),
    ("companyIndustryCommerceChange", "工商变更"),
    ("companyBranch", "分支机构(工商)"),
    ("companyGroup", "集团成员"),
    ("companySupplier", "供应商"),
    ("companyClient", "客户"),
    ("qualification", "资质证书"),
    ("stockImpawnNow", "股权质押"),
    ("punishmentXzcf", "行政处罚"),
    ("companyVcCompetitor", "竞品"),
    ("listingNoticeEnt", "上市公告"),
    ("beneficialOwner", "受益所有人"),
    ("beneficiaryShareHolderGraphics", "受益股东图谱"),
    # 拼音简称的猜测（gqcz=股权穿透 / dcdy=动产抵押 / qsxx=清算信息）
    ("gqcz", "股权穿透(拼音)"),
    ("dcdy", "动产抵押(拼音)"),
    ("qsxx", "清算信息(拼音)"),
    ("trademark", "商标(旧猜测,应失败)"),
    ("patent", "专利(旧猜测,应失败)"),
    ("cpwsList", "裁判文书(旧猜测,应失败)"),
    ("judicialCase", "司法案件(旧猜测,应失败)"),
    ("conRatio", "股权穿透(旧猜测,应失败)"),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--token-file", required=True)
    ap.add_argument("--business-id", required=True)
    ap.add_argument("--name", required=True)
    a = ap.parse_args()

    c = Client(make_args(a.token_file, a.business_id, a.name))

    order = c.call(
        "api/v1/query-orders/create-async",
        query={
            "businessId": a.business_id,
            "name": a.name,
            "keyType": "ent",
            "queryType": "1",
        },
    )
    order_no = (order.get("data") or {}).get("orderNo")
    if not order_no:
        print("建单失败:", json.dumps(order, ensure_ascii=False)[:300])
        return 1
    print("orderNo =", order_no)
    print()

    ok, empty, bad = [], [], []
    for dim, label in CANDIDATES:
        # 必须显式声明 json：按 form 发出去服务端解析不到 body，一律 9999 system error
        r = c.call(
            "api/v1/companies/dimension/list/" + dim,
            ctype="application/json",
            body={"orderNo": order_no, "pageSize": 10},
        )
        code = r.get("code")
        data = r.get("data")
        if code != 20000:
            state = "ERR"
            detail = str(r.get("msg") or r.get("message") or "")[:40]
            bad.append((dim, label, code, detail))
        elif data is None:
            state = "空"
            detail = "data:null"
            empty.append((dim, label))
        else:
            api = data.get("apiData") if isinstance(data, dict) else data
            n = len(api) if isinstance(api, list) else ("dict" if isinstance(api, dict) else type(api).__name__)
            total = data.get("totalCount") if isinstance(data, dict) else ""
            state = "✓"
            detail = f"{n} 条 / totalCount={total}"
            ok.append((dim, label, detail))
        print(f"  {state:2s} {dim:26s} {label:16s} {detail}")

    print()
    print(f"可用 {len(ok)} / 空 {len(empty)} / 报错 {len(bad)}")
    if bad:
        print("报错明细:", bad)
    json.dump(
        {"orderNo": order_no, "ok": ok, "empty": empty, "bad": bad},
        open("dim-verify.json", "w", encoding="utf-8"),
        ensure_ascii=False,
        indent=2,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
