package top.niunaijun.blackbox.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class TrieTreeTest {

    @Test
    public void longestPrefixWinsOverShorterPrefix() {
        TrieTree tree = new TrieTree();
        tree.add("/data/data/com.foo");
        tree.add("/data/data/com.foo/lib");

        assertEquals(
                "/data/data/com.foo/lib",
                tree.search("/data/data/com.foo/lib/arm64/libtest.so")
        );
        assertEquals(
                "/data/data/com.foo",
                tree.search("/data/data/com.foo/shared_prefs/prefs.xml")
        );
    }

    @Test
    public void enforcesPathBoundary() {
        TrieTree tree = new TrieTree();
        tree.add("/data/data/com.foo");

        assertNull(tree.search("/data/data/com.foobar/files/a.txt"));
        assertNull(tree.search("/data/data/com.foo2"));
        assertEquals("/data/data/com.foo", tree.search("/data/data/com.foo"));
    }

    @Test
    public void handlesTrailingSlashAndExactFileRules() {
        TrieTree tree = new TrieTree();
        tree.add("/proc/self/cmdline");
        tree.add("/data/misc/profiles/");

        assertEquals("/proc/self/cmdline", tree.search("/proc/self/cmdline"));
        assertEquals("/data/misc/profiles/", tree.search("/data/misc/profiles/cur/0/com.foo"));
        assertNull(tree.search(null));
        assertNull(tree.search("/system/framework/framework.jar"));
    }
}
