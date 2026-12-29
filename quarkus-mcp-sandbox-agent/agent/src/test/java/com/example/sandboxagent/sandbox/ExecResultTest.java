package com.example.sandboxagent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ExecResultTest {

    @Test
    void rendersExitCodeAndStreams() {
        String text = new ExecResult("hi\n", "warn\n", 0, 5, false, null).forModel(100);
        assertTrue(text.startsWith("exit_code: 0\n"));
        assertTrue(text.contains("stdout:\nhi"));
        assertTrue(text.contains("stderr:\nwarn"));
    }

    @Test
    void saysWhenThereIsNoOutput() {
        assertTrue(new ExecResult("", "", 0, 1, false, null).forModel(100).contains("(no output)"));
    }

    @Test
    void putsTheNoticeFirstAndReportsATimeout() {
        String text = new ExecResult("", "", -1, 1, true, "new sandbox").forModel(100);
        assertTrue(text.startsWith("note: new sandbox\n"));
        assertTrue(text.contains("killed"));
    }

    @Test
    void clipKeepsTheStartAndTheEnd() {
        String text = "A".repeat(50) + "B".repeat(50) + "TRACEBACK-END";
        String clipped = ExecResult.clip(text, 40);
        assertTrue(clipped.startsWith("A".repeat(20)));
        assertTrue(clipped.endsWith("TRACEBACK-END"), "the end is what names the error");
        assertTrue(clipped.contains("characters not shown"));
        assertFalse(clipped.contains("B".repeat(30)));
    }

    @Test
    void clipLeavesShortTextAlone() {
        assertEquals("short", ExecResult.clip("short", 40));
    }
}
