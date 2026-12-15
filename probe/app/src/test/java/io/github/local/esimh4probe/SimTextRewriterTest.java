package io.github.local.esimh4probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

public class SimTextRewriterTest {
    @Test
    public void rewritesTheSwitchHint() {
        assertEquals("与卡槽2中的eSIM卡同步开启或关闭",
                SimTextRewriter.rewrite("打开后 eSIM 将替换 SIM 卡 2").toString());
        assertEquals("與卡槽2中的eSIM卡同步開啟或關閉",
                SimTextRewriter.rewrite("開啟後 eSIM 將取代 SIM 卡 2").toString());
    }

    @Test
    public void rewritesTheTurnOffQuestion() {
        assertEquals("关闭eSIM将同时停用卡槽2中的eSIM卡。是否关闭？",
                SimTextRewriter.rewrite("是否关闭 eSIM 并切换至 SIM 卡 2？").toString());
        assertEquals("Turning off eSIM also turns off the eSIM card in slot 2. Turn it off?",
                SimTextRewriter.rewrite("Turn off eSIM and switch to SIM 2?").toString());
    }

    @Test
    public void leavesOtherTextsAlone() {
        for (String text : new String[]{"SIM 卡 2", "eSIM", "管理 eSIM", "Manage eSIM for SIM 2", ""}) {
            assertSame(text, SimTextRewriter.rewrite(text));
        }
        assertNull(SimTextRewriter.rewrite(null));
    }
}
