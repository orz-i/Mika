package com.wangzan101.mika.core.knowledge

import org.junit.Assert.assertTrue
import org.junit.Test

/** 风鸟取数脚本随包,且清单里标为可运行。 */
class FengniaoScriptTest {

    @Test fun queryScriptShipsAsRunnable() {
        val runnable = GuideCatalog.loadBundled().runnableScripts()
        val skill = "skills/fengniao-query"
        val script = "scripts/fengniao.py"
        assertTrue("$skill/$script not shipped", "$skill/$script" in runnable)
    }
}
