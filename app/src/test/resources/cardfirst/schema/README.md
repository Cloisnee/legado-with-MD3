# 输出结构Schema

JSON Schema为机器可读形状参考，`validate_package.py`内有本包所用关键词的轻量校验。生产无需引入JSON Schema运行库，应以Serializable DTO和确定性ID/ev校验实现合同。

Schema不能表达的动态规则须补专测：ev最大N、正式ID在题内、每组target集合、引用跨书/环、路人别名归零、合并后临时号全替换、S3全量1..N、S3合法编号、人物情绪/指导软修。

S3 schema故意只验数组基本形状，动态闭集/软修在01定义；不能让Schema替本地决定人物归属。S2 C的target非空与A分支参数等须业务结构校验。
