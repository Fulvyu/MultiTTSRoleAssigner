#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
构建并导出超轻量统计中文 NER 模型资产 (app/src/main/assets/ner_model.json.gz)。
包含：
  1. 常见中文单姓与复姓及先验权重
  2. BMES 4 状态隐马尔可夫/结构化 Viterbi 转移与字符级发射参数
  3. 中文网文对话触发动词（前导/后置）及听话人介词排除词
  4. 称谓后缀与角色头衔字典（含性别与年龄段绑定）
  5. 网文高频停用词与非人名屏蔽词表
  6. 性别字先验表与上下文外貌/行为线索词
"""

import gzip
import json
import re
from pathlib import Path


def load_gender_regex_chars(regex_txt_path: Path) -> tuple[list[str], list[str]]:
    """从 名称正则.txt 精确提取男女特征汉字有序列表（保留越靠前特征越强的原始梯度顺序）。"""
    text = regex_txt_path.read_text(encoding="utf-8")
    male_chars: list[str] = []
    female_chars: list[str] = []

    m_male = re.search(r"男性名称正则[\s\S]*?\.\*\[([^\]]+)\]\+?\.\*", text)
    if m_male:
        seen = set()
        for ch in m_male.group(1):
            if ch not in seen and "\u4e00" <= ch <= "\u9fff":
                seen.add(ch)
                male_chars.append(ch)

    m_female = re.search(r"女性名称正则[\s\S]*?\.\*\[([^\]]+)\]\+?\.\*", text)
    if m_female:
        seen = set()
        for ch in m_female.group(1):
            if ch not in seen and "\u4e00" <= ch <= "\u9fff":
                seen.add(ch)
                female_chars.append(ch)

    assert len(male_chars) > 100 and len(female_chars) > 100, (
        f"名称正则解析数量异常: male={len(male_chars)}, female={len(female_chars)}"
    )

    return male_chars, female_chars


def build_model() -> dict:
    # 核心高频单姓（权重更高）与常见单姓（覆盖百家姓主流及小说常用姓）
    top_surnames = list(
        "李王张刘陈杨黄赵周吴徐孙胡朱高林何郭马罗梁宋郑谢韩唐冯于董萧程曹袁邓许傅沈曾彭吕苏卢蒋蔡贾丁魏薛叶阎余潘杜戴夏钟汪田任姜范方石姚谭廖邹熊金陆郝孔白崔康毛邱秦江史顾侯邵孟龙万段雷钱汤尹黎易常武乔贺赖龚文"
    )
    extra_surnames = list(
        "庞樊兰殷施陶洪翟安颜倪严牛温芦季俞章鲁葛伍韦申尤毕聂丛焦向柳邢路岳齐沿梅莫庄辛管祝左涂谷祁时舒耿牟卜肖詹关苗凌费纪靳童欧甄成游阳裴席卫查屈鲍位覃霍翁隋植甘景薄单包司柏宁柯阮桂闵解强柴华车冉房边辜吉饶刁牧"
        "池荣巫傅蓝傅穆晏滕殷寇楚姬燕项敖狄屠宿封宣郁闻茅荣宗郁缪连窦虞奚伊戚蓝"
    )
    common_surnames = {}
    for idx, ch in enumerate(top_surnames):
        common_surnames[ch] = 2.6 if idx < 35 else 2.2
    for ch in extra_surnames:
        if ch not in common_surnames:
            common_surnames[ch] = 1.85

    compound_surnames = [
        "欧阳", "上官", "司马", "诸葛", "东方", "令狐", "慕容", "皇甫", "公孙", "长孙",
        "夏侯", "尉迟", "宇文", "端木", "南宫", "独孤", "百里", "司徒", "司空", "轩辕",
        "呼延", "太史", "拓跋", "赫连", "耶律", "完颜", "申屠", "公羊", "西门", "东郭",
        "北宫", "闻人", "宗政", "濮阳", "淳于", "单于", "仲孙", "钟离", "鲜于", "闾丘",
        "微生", "左丘", "东门", "南门", "谷梁", "段干", "百里", "梁丘", "夏侯", "赫连",
        "令", "阴", "令", "追",  # 注：单字保留；此处仅列二字复姓
    ]
    compound_surnames = sorted(set(s for s in compound_surnames if len(s) == 2))

    # 高频人名用字（提升名字内部/尾字得分，压制随机双字误报）
    male_name_chars = list(
        "伟刚勇毅俊峰强军平保东文辉力明永健世广志义兴良海山仁波宁贵福生龙元全国胜学祥才发武新利清飞彬富顺信子杰涛昌成康星光天达安岩中茂进林有坚和彪博诚先敬震振壮会思群豪心邦承乐绍功松善厚庆磊民友裕河哲江超浩亮政谦亨奇固之轮翰朗伯宏言若鸣朋斌梁栋维启克伦翔旭鹏泽晨辰士以建家致树炎德行时泰盛雄琛钧冠策腾楠榕风航弘渊寒云逸尘霄墨轩烨昊阳玄枫远追道平渊奎盛善"
    )
    female_name_chars = list(
        "秀娟英华慧巧美娜静淑惠珠翠雅芝玉萍红娥玲芬芳燕彩春菊兰凤洁梅琳素云莲真环雪荣爱妹霞香月莺媛艳瑞凡佳嘉琼勤珍贞莉桂娣叶璧璐娅琦晶妍茜秋珊莎锦黛青倩婷姣婉娴瑾颖露瑶怡婵雁蓓纨仪荷丹蓉眉君琴蕊薇菁梦岚苑婕馨瑗琰韵融园艺咏卿聪澜纯毓悦昭冰爽琬茗羽希宁欣飘育滢馥筠柔竹霭凝晓欢霄枫芸菲寒伊亚宜可姬舒影荔枝思丽清灵语嫣澄佩"
    )
    neutral_name_chars = list(
        "小大老阿子之亦然安若一二三四五六七八九十福禄寿青玄白红黑紫金银玉石木水火土风雷电"
    )

    # 非人名边框/虚词/介词/动词/连接词（在 Viterbi 发射中给予重罚，切断实体边界）
    non_name_boundary_chars = list(
        "的了着过得地吗呢吧啊呀哦嗯哼哈喂唉呸"
        "在从向对朝给把被让叫使由跟和与同及而但可却虽因所为"
        "这那哪谁何怎几每各某本该此其位个名只群些"
        "我你他她它们咱"
        "说问道讲谈喊叫喝骂笑哭叹哼怒回"
        "看盯望听闻想觉知懂明白站坐走跑来去进出上下开关拿取放"
        "又再还更便刚正已曾将敢肯能要皱摸拄提拍拉抓扶推掀踢咬喘颤跪蹲躲闪"
        "一二三四五六七八九十百千万亿两半"
        "，。！？；：“”‘’「」『』（）()【】《》、…—\n\r\t "
    )

    # BMES 状态转移矩阵 (对数权重，状态顺序: 0=B, 1=M, 2=E, 3=S/O)
    # 校准单姓+双字名（三字姓名）路径先验：非边界常规汉字优先完整闭合三字名，遇虚词/动作字立刻截断为二字名
    viterbi_params = {
        "states": ["B", "M", "E", "O"],
        "initLogProb": {"B": -0.9, "M": -99.0, "E": -99.0, "O": -0.3},
        "transLogProb": {
            "B": {"B": -99.0, "M": -0.50, "E": -0.65, "O": -99.0},
            "M": {"B": -99.0, "M": -2.60, "E": -0.15, "O": -99.0},
            "E": {"B": -2.4, "M": -99.0, "E": -99.0, "O": -0.15},
            "O": {"B": -1.2, "M": -99.0, "E": -99.0, "O": -0.35},
        },
        "nameCharBonus": 1.15,
        "boundaryPenalty": -4.5,
        "defaultNameMidLog": 0.15,
        "defaultOutLog": -0.35,
    }

    # 引号前常见说话动词/短语（优先按长词匹配）
    speech_verbs_before = [
        "忍不住开口", "冷笑一声道", "冷哼一声道", "淡淡开口道", "微微一笑道", "沉吟片刻道",
        "叹了口气道", "皱了皱眉道", "转过头说道", "笑着开口道", "低声说道", "沉声说道",
        "冷冷说道", "淡淡说道", "轻声说道", "大声喊道", "高声喝道", "急忙问道", "连忙问道",
        "好奇问道", "疑惑问道", "开口问道", "反问道", "追问道", "笑着道", "冷笑道", "嘲讽道",
        "讥笑道", "苦笑道", "干笑道", "大笑道", "微笑道", "沉声道", "低声道", "轻声道",
        "高声道", "大声道", "厉声道", "冷声道", "淡淡道", "漠然道", "平静道", "严肃道",
        "正色道", "急切道", "焦急道", "惊呼道", "惊叫道", "惊讶道", "诧异道", "疑惑道",
        "好奇道", "不解道", "叹息道", "感慨道", "无奈道", "愤怒道", "恼怒道", "怒喝道",
        "怒吼道", "喝道", "吼道", "嘶吼道", "咆哮道", "喊道", "叫道", "嚷道", "嘀咕道",
        "嘟囔道", "喃喃道", "自语道", "自言自语道", "哼道", "冷哼道", "接话道", "插嘴道",
        "插口道", "提醒道", "吩咐道", "叮嘱道", "嘱咐道", "安慰道", "劝道", "解释道",
        "补充道", "回应道", "回答道", "答道", "问道", "说道", "开口道", "传音道", "感叹道",
        "哽咽道", "哭诉道", "哀求道", "恳求道", "请求道", "汇报", "禀报", "启禀", "回禀",
        "开口", "说道", "问道", "答道", "喊道", "叫道", "笑道", "叹道", "骂道", "道", "说", "问", "喊", "叫", "喝",
        "冷哼一声", "冷笑一声", "轻笑一声", "叹了口气", "皱了皱眉", "微微一笑", "沉吟片刻",
        "眼神冰冷", "目光一冷", "脸色一沉", "推了推眼镜", "摇了摇头", "点了点头", "眯起眼睛", "挑了挑眉"
    ]

    # 引号后常见补充说话动作（包含前导动词全集，按长度降序确保“……”XXX惊呼道 完整剥离）
    speech_verbs_after = sorted(
        set(speech_verbs_before)
        | {
            "道", "说", "问", "喊", "笑",
            "点头", "摇头", "摆手", "摆了摆手", "叹了口气", "冷哼一声", "淡淡开口",
            "后退两步", "死死盯着", "转身离开", "面无表情"
        },
        key=lambda x: (-len(x), x),
    )

    # 听话人引导介词（出现“对/向/朝/跟/冲/看着/盯着 + 名字 + 说”时，该名字大概率是听话人而非说话人）
    listener_prepositions = [
        "对着", "朝着", "向着", "望着", "看着", "盯着", "瞪着", "瞧着", "拉着", "拍着",
        "扶着", "抓着", "跟", "对", "向", "朝", "冲", "替", "为", "帮", "给", "问"
    ]

    # 网文高频非人名停用词与误识别黑名单
    stopwords = sorted(set([
        # 代词与泛指人称
        "自己", "大家", "众人", "所有人", "诸位", "各位", "大伙", "伙计", "哥们", "兄弟们",
        "有人", "没人", "无人", "某人", "那人", "此人", "来人", "旁人", "别人", "他人", "外人",
        "对方", "双方", "彼此", "咱们", "我们", "你们", "他们", "她们", "它们", "人家", "在下",
        "本座", "本尊", "本王", "本宫", "朕", "老夫", "老朽", "贫道", "贫僧", "小女子", "晚辈",
        "前辈", "大人", "阁下", "足下", "公子", "姑娘", "小姐", "少爷", "老爷", "夫人", "太太",
        "声音", "语气", "话音", "声音刚落", "话音未落", "话音刚落",
        # 动作/情绪/神态/心理高频误匹配
        "开口", "说话", "问道", "说道", "回答", "回应", "解释", "补充", "提醒", "吩咐", "叮嘱",
        "安慰", "嘲讽", "冷笑", "微笑", "苦笑", "大笑", "干笑", "傻笑", "笑声", "哭声", "叹息",
        "点头", "摇头", "皱眉", "挑眉", "睁眼", "闭眼", "抬头", "低头", "转头", "回头", "起身",
        "站起", "坐下", "走来", "走近", "走进", "走出", "离开", "回来", "出现", "消失", "沉默",
        "愣住", "一愣", "一怔", "一惊", "顿时", "突然", "忽然", "猛地", "连忙", "急忙", "赶紧",
        "立刻", "马上", "片刻", "半晌", "许久", "良久", "终于", "果然", "居然", "竟然", "其实",
        "难道", "只是", "不过", "但是", "可是", "然而", "而且", "并且", "所以", "因此", "于是",
        "此时", "此刻", "这时", "那时", "现在", "刚才", "刚刚", "以前", "以后", "之后", "之前",
        "今天", "明天", "昨天", "今晚", "今夜", "半夜", "清晨", "傍晚", "黄昏", "中午", "下午",
        "这里", "那里", "哪里", "里面", "外面", "上面", "下面", "前面", "后面", "旁边", "周围",
        "心中", "心里", "脑海", "眼中", "眼里", "眉头", "脸色", "神色", "表情", "目光", "眼神",
        "嘴角", "唇角", "脸上", "身上", "手里", "手中", "脚下", "眼前", "耳边", "身旁", "身后",
        "什么", "怎么", "为什么", "干嘛", "多少", "怎样", "如何", "哪个", "哪些", "这样", "那样",
        "知道", "明白", "理解", "觉得", "感觉", "认为", "以为", "怀疑", "确定", "决定", "打算",
        "准备", "希望", "想要", "需要", "喜欢", "讨厌", "害怕", "担心", "紧张", "兴奋", "激动",
        "愤怒", "生气", "失望", "绝望", "伤心", "难过", "开心", "高兴", "满意", "佩服", "好奇",
        "看着", "盯着", "望着", "瞧着", "笑着", "哭着", "说着", "想着", "听着", "站着", "坐着",
        "一边", "一面", "同时", "一起", "一块", "一同", "单独", "亲自", "故意", "顺便", "随便",
        "确实", "的确", "肯定", "一定", "必然", "大概", "或许", "也许", "可能", "好像", "似乎",
        "仿佛", "宛如", "犹如", "简直", "实在", "真是", "太好", "不好", "不错", "没关系", "不要紧",
        "不行", "可以", "没问题", "为什么", "不是", "没有", "不要", "不能", "不会", "不用",
        "一旁", "众人", "全场", "四周", "空气", "气氛", "现场", "大厅", "房间", "客厅", "门外",
        "门口", "窗外", "走廊", "楼下", "楼上", "山顶", "山下", "村里", "城里", "店里", "车里",
        "电话", "手机", "微信", "消息", "新闻", "事情", "问题", "办法", "机会", "结果", "情况",
        "意思", "样子", "模样", "气息", "实力", "境界", "修为", "灵力", "内力", "真气", "法力",
        "系统", "宿主", "面板", "任务", "奖励", "提示", "广播", "旁白", "画外音", "念白",
        # 容易触发姓氏误判的常见词
        "王八", "王者", "王子", "王朝", "李子", "张嘴", "张口", "张开", "张望", "刘海", "陈旧",
        "杨柳", "黄河", "黄昏", "黄色", "黄金", "赵国", "周围", "周边", "周末", "吴国", "孙子",
        "胡说", "胡闹", "胡乱", "朱红", "高山", "高手", "高度", "高原", "高兴", "高级", "林子",
        "林中", "何时", "何必", "何况", "如何", "郭外", "马车", "马上", "马路", "马匹", "罗马",
        "梁柱", "宋朝", "谢谢", "韩语", "唐朝", "冯虚", "于此", "于是", "由于", "关于", "对于",
        "至于", "程度", "流程", "过程", "日程", "袁满", "许久", "许多", "也许", "沈默", "曾经",
        "苏醒", "复苏", "江苏", "卢布", "蔬菜", "贾宝", "丁点", "魏国", "叶落", "叶子", "茶叶",
        "多余", "其余", "余下", "石碑", "石头", "岩石", "宝石", "钻石", "金子", "金钱", "金属",
        "金色", "陆地", "陆续", "大陆", "内陆", "白雪", "白天", "白色", "明白", "空白", "黑白",
        "蛋白", "孟浪", "雷电", "雷声", "打雷", "钱财", "钱包", "金钱", "汤药", "汤水", "鸡汤",
        "容易", "常人", "平常", "正常", "非常", "日常", "武功", "武器", "武者", "武装", "文雅",
        "文字", "文化", "文章", "文件", "古文", "上官", "下官", "长官", "军官", "东方", "西方",
        "南方", "北方", "东边", "西边", "司空", "公司", "司机", "司令", "司法", "完美", "完全",
        "完成", "无比", "安稳", "安静", "安全", "安排", "安慰", "安顿", "风云", "风雨", "风声",
        "风格", "风景", "花朵", "花园", "花钱", "春天", "夏天", "秋天", "冬天", "江水", "江湖",
        "江山", "山峰", "山谷", "山洞", "山路", "山脉", "海水", "海洋", "海底", "海面", "海风",
        "云朵", "云层", "风云", "月光", "月亮", "阳光", "太阳", "星辰", "星空", "天地", "天空",
        "天下", "天才", "天色", "天亮", "天黑", "道理", "道路", "难道", "知道", "说道", "问道",
        "真君", "大人", "长老", "师傅", "师父", "师兄", "师姐", "师弟", "师妹", "师尊", "弟子",
        "掌门", "宗主", "门主", "帮主", "寨主", "城主", "村长", "镇长", "族长", "家长", "队长",
        "组长", "班长", "院长", "校长", "局长", "部长", "主任", "经理", "老板", "总裁", "董事长",
        "大爷", "大妈", "大叔", "大婶", "大娘", "大伯", "二伯", "三叔", "四叔", "老头", "老太",
        "老奶奶", "老婆婆", "老太太", "老爷爷", "老先生", "老前辈", "年轻人", "小伙子", "小姑娘",
        "小女孩", "小男孩", "小朋友", "老朋友", "服务员", "售货员", "保安", "警察", "医生", "护士",
        "老师", "教授", "学生", "同学", "同事", "朋友", "邻居", "路人", "行人", "众人", "黑衣人",
        "白衣人", "蒙面人", "神秘人", "男人", "女人", "男子", "女子", "少年", "少女", "青年",
        "中年", "老年", "老者", "孩童", "小孩", "儿童", "婴儿", "宝宝", "娃儿", "大汉", "壮汉",
        "汉子", "美女", "帅哥", "混混", "恶霸", "强盗", "土匪", "劫匪", "杀手", "刺客", "鬼魂",
        "女鬼", "妖怪", "怪物", "丧尸", "傀儡"
    ]))

    # 称谓字典：{后缀/头衔词: {"gender": "...", "ageGroup": "...", "weight": float}}
    # 注意：作为“具体称谓后缀”时可以拼接单姓/复姓成角色名（如 秦叔、山大爷、李长老、田老头、赵老师）
    titles = {
        # 老年男
        "爷爷": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "太爷": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "大爷": {"gender": "MALE", "ageGroup": "ELDER", "weight": 9.5},
        "老爷子": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老头": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老头子": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老汉": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老翁": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老叟": {"gender": "MALE", "ageGroup": "ELDER", "weight": 10.0},
        "老丈": {"gender": "MALE", "ageGroup": "ELDER", "weight": 9.5},
        "老伯": {"gender": "MALE", "ageGroup": "ELDER", "weight": 9.5},
        "老叔": {"gender": "MALE", "ageGroup": "ELDER", "weight": 8.5},
        "老祖": {"gender": "MALE", "ageGroup": "ELDER", "weight": 8.0},
        "太上长老": {"gender": "MALE", "ageGroup": "ELDER", "weight": 8.5},
        "公公": {"gender": "MALE", "ageGroup": "ELDER", "weight": 9.0},
        # 大叔/中年男
        "叔": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "大叔": {"gender": "MALE", "ageGroup": "MATURE", "weight": 10.0},
        "伯": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.0},
        "大伯": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "伯伯": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "伯父": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "叔叔": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "舅": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.0},
        "舅舅": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "爸": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "爹": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "父": {"gender": "MALE", "ageGroup": "MATURE", "weight": 8.0},
        "师傅": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "师父": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "大师": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "道长": {"gender": "MALE", "ageGroup": "MATURE", "weight": 8.0},
        "真人": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "长老": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "老爷": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.5},
        "老板": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.0},
        "总": {"gender": "MALE", "ageGroup": "MATURE", "weight": 6.5},
        "董": {"gender": "MALE", "ageGroup": "MATURE", "weight": 6.5},
        "局长": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.0},
        "主任": {"gender": "MALE", "ageGroup": "MATURE", "weight": 6.5},
        "村长": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        "将军": {"gender": "MALE", "ageGroup": "MATURE", "weight": 8.0},
        "大汉": {"gender": "MALE", "ageGroup": "MATURE", "weight": 9.0},
        # 青年男
        "哥": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "大哥": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "哥哥": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "师兄": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "师弟": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.0},
        "学长": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.0},
        "学弟": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.0},
        "少爷": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "公子": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.5},
        "少主": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 9.0},
        "先生": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 8.5},
        "郎": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 8.0},
        "君": {"gender": "MALE", "ageGroup": "YOUNG", "weight": 7.5},
        "真君": {"gender": "MALE", "ageGroup": "MATURE", "weight": 7.5},
        # 少年/男童
        "少年": {"gender": "MALE", "ageGroup": "BOY", "weight": 10.0},
        "小子": {"gender": "MALE", "ageGroup": "BOY", "weight": 8.5},
        "小弟": {"gender": "MALE", "ageGroup": "BOY", "weight": 8.5},
        "男童": {"gender": "MALE", "ageGroup": "BOY", "weight": 10.0},
        "男孩": {"gender": "MALE", "ageGroup": "BOY", "weight": 10.0},
        "童子": {"gender": "MALE", "ageGroup": "BOY", "weight": 9.5},
        "弟弟": {"gender": "MALE", "ageGroup": "BOY", "weight": 8.5},
        # 老年女
        "奶奶": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "阿奶": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "姥姥": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "外婆": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "婆婆": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老婆婆": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老太太": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老太": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老奶奶": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老妪": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 10.0},
        "老尼": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 9.5},
        "太后": {"gender": "FEMALE", "ageGroup": "ELDER", "weight": 9.0},
        # 中年女/姨
        "姨": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.5},
        "阿姨": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.5},
        "大妈": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 10.0},
        "大婶": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 10.0},
        "大娘": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 10.0},
        "婶": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.5},
        "婶婶": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.5},
        "姑": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 8.5},
        "姑姑": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "妈": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.5},
        "娘": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "母": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 8.0},
        "夫人": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "太太": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "嫂": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "嫂子": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        "皇后": {"gender": "FEMALE", "ageGroup": "MATURE", "weight": 9.0},
        # 青年女
        "姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "姐姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "大姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.0},
        "师姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "师妹": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "学姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "学妹": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "小姐": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "姑娘": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "仙子": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "女神": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "公主": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "圣女": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.5},
        "女士": {"gender": "FEMALE", "ageGroup": "YOUNG", "weight": 9.0},
        # 少女/女童
        "妹": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 8.5},
        "妹妹": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.0},
        "小妹": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.0},
        "少女": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.5},
        "女童": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 10.0},
        "女孩": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.5},
        "丫头": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.5},
        "丫鬟": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 9.0},
        "萝莉": {"gender": "FEMALE", "ageGroup": "GIRL", "weight": 10.0},
    }

    # 上下文线索词（用于 ProfileInferer 辅助判断性别与年龄段）
    context_cues = {
        "male": ["胡须", "胡子", "喉结", "大汉", "壮汉", "汉子", "男人", "男子", "少年", "小伙", "俊朗", "英俊", "阳刚", "西装", "兄弟", "哥们", "爷们", "老头", "老汉", "大叔"],
        "female": ["秀眉", "俏脸", "娇躯", "裙摆", "裙子", "长发", "柳眉", "红唇", "粉拳", "酥胸", "玉手", "女子", "女人", "少女", "姑娘", "美人", "美女", "佳人", "美妇", "少妇", "老妪", "老婆婆", "老太太", "闺蜜"],
        "elder": ["白发", "银发", "苍老", "白须", "鹤发", "拐杖", "拄拐", "老态", "慈祥", "垂暮", "满脸皱纹", "皱纹", "年迈", "老迈", "花甲", "古稀"],
        "mature": ["中年", "沉稳", "大叔", "胡茬", "沧桑", "中年男子", "中年妇女", "美妇", "少妇", "老练", "蓄须"],
        "young": ["青年", "俊朗", "清秀", "年轻", "风华正茂", "青春", "御姐", "知性"],
        "child": ["稚嫩", "奶声奶气", "童声", "小学生", "初中生", "孩童", "幼童", "小屁孩", "天真", "稚气", "十一二岁", "七八岁", "五六岁"],
    }

    root = Path(__file__).resolve().parent.parent
    regex_txt = root / "tools" / "source_configs" / "名称正则.txt"
    male_regex_chars, female_regex_chars = (
        load_gender_regex_chars(regex_txt) if regex_txt.exists() else ([], [])
    )

    # 常见导致 2 字人名吞字的动词/神态/生理起手单字（绝不包含 叔哥姐爷奶 等称谓）
    single_title_chars = {k for k in titles.keys() if len(k) == 1}
    raw_swallowed = list(
        "冷微轻沉淡缓猛急低高笑哼怒惊皱叹盯望看点摇回转起站走坐摆摸伸抬挥拍瞪愣呆顿"
        "突忽连赶立马直静默咬抓推拉掀放拿取收吐呼吸喘说道问喊叫喝骂答接插开闭睁侧扭偏"
        "眼神脸嘴眉手脚头声气步身躯影心"
    )
    swallowed_trailing_chars = sorted(set(raw_swallowed) - single_title_chars)

    return {
        "version": 2,
        "commonSurnames": common_surnames,
        "compoundSurnames": compound_surnames,
        "maleNameChars": male_name_chars,
        "femaleNameChars": female_name_chars,
        "neutralNameChars": neutral_name_chars,
        "maleRegexChars": male_regex_chars,
        "femaleRegexChars": female_regex_chars,
        "swallowedTrailingChars": swallowed_trailing_chars,
        "nonNameBoundaryChars": non_name_boundary_chars,
        "viterbiParams": viterbi_params,
        "speechVerbsBefore": sorted(set(speech_verbs_before), key=lambda x: (-len(x), x)),
        "speechVerbsAfter": sorted(set(speech_verbs_after), key=lambda x: (-len(x), x)),
        "listenerPrepositions": sorted(set(listener_prepositions), key=lambda x: (-len(x), x)),
        "stopwords": stopwords,
        "titles": titles,
        "contextCues": context_cues,
    }


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    out_path = root / "app" / "src" / "main" / "assets" / "ner_model.json"
    gz_old = root / "app" / "src" / "main" / "assets" / "ner_model.json.gz"
    if gz_old.exists():
        gz_old.unlink()
    out_path.parent.mkdir(parents=True, exist_ok=True)

    model = build_model()
    raw_bytes = json.dumps(model, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    out_path.write_bytes(raw_bytes)

    size_kb = out_path.stat().st_size / 1024.0
    print(
        f"成功生成 {out_path} ({size_kb:.1f} KB) | "
        f"单姓={len(model['commonSurnames'])}, 复姓={len(model['compoundSurnames'])}, "
        f"男正则={len(model['maleRegexChars'])}, 女正则={len(model['femaleRegexChars'])}, "
        f"吞字表={len(model['swallowedTrailingChars'])}, 称谓={len(model['titles'])}"
    )


if __name__ == "__main__":
    main()
