package com.ecat.Utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

import com.ecat.core.Utils.loader.archive.Archive;
import com.ecat.core.Utils.loader.archive.JarFileArchive;
import java.util.stream.Collectors;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Utils.CustomClassLoader;
import com.ecat.core.Utils.EcatClassLoader;

/**
 * 集成加载器资源查找顺序:web 静态命名空间(static/ public/ resources/ META-INF/resources/)自身 URL 优先、
 * 父链兜底;其余资源与类查找仍 parent-first;复数枚举不丢父链。
 * 场景=被依赖集成在共享层、叶子自身 jar 有同名资源(static/index.html、logback.xml 这类
 * 「取第一个」的查找);叶子必须拿到自己 jar 里的那份。全在临时目录造 jar,零 sleep 零 mock。
 */
public class CustomClassLoaderResourceLookupTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** 同名资源两边都有 → 拿自身 jar 里的(父链那份不再顶替)。 */
    @Test
    public void getResource_ownJarWinsOverSharedLayer() throws Exception {
        Path parentJar = jar("parent", entry("static/index.html", "shared-layer"), entry("only-parent.txt", "P"),
                dupClassEntry("parent"));
        Path ownJar = jar("own", entry("static/index.html", "own-jar"), entry("only-own.txt", "O"), dupClassEntry("own"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            URL url = loader.getResource("static/index.html");
            assertNotNull(url);
            assertEquals("own-jar", read(url));
            try (InputStream in = loader.getResourceAsStream("static/index.html")) {
                assertEquals("getResourceAsStream 跟随同一顺序", "own-jar", readAll(in));
            }
        }
    }

    /** 自身没有 → 回落父链(共享层提供的资源仍可见,类可见性语义不变)。 */
    @Test
    public void getResource_fallsBackToParentWhenOwnJarLacksIt() throws Exception {
        Path parentJar = jar("parent", entry("only-parent.txt", "P"));
        Path ownJar = jar("own", entry("only-own.txt", "O"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            assertEquals("P", read(loader.getResource("only-parent.txt")));
            assertEquals("O", read(loader.getResource("only-own.txt")));
        }
    }

    /** 复数枚举仍含父链与自身(classpath* 扫描需要全部,不能因为改单数而丢父链那份)。 */
    @Test
    public void getResources_stillEnumeratesParentAndOwn() throws Exception {
        Path parentJar = jar("parent", entry("META-INF/shared.txt", "P"));
        Path ownJar = jar("own", entry("META-INF/shared.txt", "O"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            List<URL> all = Collections.list(loader.getResources("META-INF/shared.txt"));
            Set<String> contents = readAllOf(all);
            assertEquals(2, all.size());
            assertEquals(new HashSet<>(Arrays.asList("P", "O")), contents);
        }
    }

    /** 类查找不受影响:同名类两边都有 → 仍是父链那份(共享层「让依赖者看到被依赖集成的类」的目的保留)。 */
    @Test
    public void loadClass_staysParentFirst() throws Exception {
        Path parentJar = jar("parent", dupClassEntry("parent"));
        Path ownJar = jar("own", dupClassEntry("own"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            Class<?> clazz = loader.loadClass("com.ecat.fixture.Dup");
            URL source = clazz.getProtectionDomain().getCodeSource().getLocation();
            assertTrue("类必须来自父链那份(父 jar),实际=" + source,
                    source.toString().contains("/parent"));
        }
    }

    /** 自身与父链都没有 → null(不抛、不伪造)。 */
    @Test
    public void getResource_returnsNullWhenAbsentEverywhere() throws Exception {
        Path parentJar = jar("parent", entry("only-parent.txt", "P"));
        Path ownJar = jar("own", entry("only-own.txt", "O"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            assertNull(loader.getResource("absent/everywhere.txt"));
        }
    }

    /** 三层链(根 ecat → 共享层 ecat-dependent → 叶子)顺序:叶子自己的 → 共享层的 → 根的。
     *  对应 selectClassLoader 的真实拓扑:被依赖集成在共享层、叶子在共享层之下。 */
    @Test
    public void getResource_followsLeafThenSharedLayerThenRoot() throws Exception {
        Path rootJar = jar("root", entry("static/r.txt", "R"), entry("static/root-only.txt", "R"));
        Path sharedJar = jar("shared", entry("static/r.txt", "S"), entry("static/shared-only.txt", "S"));
        Path leafJar = jar("leaf", entry("static/r.txt", "L"));
        try (URLClassLoader base = new URLClassLoader(new URL[0], null);
             CustomClassLoader root = new EcatClassLoader(new URL[] { rootJar.toUri().toURL() }, base);
             CustomClassLoader shared = new EcatClassLoader(new URL[] { sharedJar.toUri().toURL() }, root);
             CustomClassLoader leaf = new EcatClassLoader(new URL[] { leafJar.toUri().toURL() }, shared)) {
            assertEquals("三者都有 → 叶子自己的", "L", read(leaf.getResource("static/r.txt")));
            assertEquals("叶子没有 → 共享层的(被依赖集成提供的资源仍可见)", "S", read(leaf.getResource("static/shared-only.txt")));
            assertEquals("叶子和共享层都没有 → 根的", "R", read(leaf.getResource("static/root-only.txt")));
            assertEquals("共享层自己查同名 → 共享层自己的(不被根顶替)", "S", read(shared.getResource("static/r.txt")));
        }
    }

    /** 隔离包变体(三参构造)同样自身优先:类隔离逻辑不影响资源查找顺序。 */
    @Test
    public void getResource_ownFirstAlsoWithIsolatedPackages() throws Exception {
        Path parentJar = jar("parent", entry("static/index.html", "shared-layer"), dupClassEntry("parent"));
        Path ownJar = jar("own", entry("static/index.html", "own-jar"), dupClassEntry("own"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             EcatClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent,
                     Collections.singletonList("com.ecat.fixture"))) {
            assertEquals("own-jar", read(loader.getResource("static/index.html")));
            // 隔离包的类仍 child-first(既有语义不变)
            assertTrue(loader.loadClass("com.ecat.fixture.Dup").getProtectionDomain().getCodeSource().getLocation()
                    .toString().contains("/own"));
        }
    }

    /** 生产形态:LoadJarUtils 用 JarFileArchive.getNestedArchives 把集成 jar 内 *.jar 条目当嵌套 URL 挂载
     *  (jar:file:outer.jar!/lib/inner.jar!/)。嵌套 URL 上的资源同样自身优先。 */
    @Test
    public void getResource_ownFirstWithNestedJarUrls() throws Exception {
        byte[] inner = jarBytes("inner", entry("static/index.html", "nested-inner"));
        Path outerJar = jar("outer", stored("lib/inner.jar", inner));
        Path parentJar = jar("parent", entry("static/index.html", "shared-layer"));
        List<URL> nested = new java.util.ArrayList<>();
        try (Archive archive = new JarFileArchive(outerJar.toFile())) {
            for (java.util.Iterator<Archive> it = archive.getNestedArchives(
                    e -> e.isDirectory() && e.getName().equals("BOOT-INF/classes/") || e.getName().endsWith(".jar"),
                    e -> true); it.hasNext(); ) {
                nested.add(it.next().getUrl());
            }
        }
        assertEquals("夹具前提:外层 jar 里恰挂到 1 个嵌套 jar", 1, nested.size());
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             EcatClassLoader loader = new EcatClassLoader(new URL[0], parent)) {
            loader.addUrls(nested.toArray(new URL[0]));
            assertEquals("nested-inner", read(loader.getResource("static/index.html")));
            assertTrue("资源 URL 应是嵌套形态", loader.getResource("static/index.html").toString().contains("!/lib/inner.jar!/"));
        }
    }

    /** 目录 URL(解压形态 classes 目录)同样自身优先。 */
    @Test
    public void getResource_ownFirstWithDirectoryUrl() throws Exception {
        Path dir = tmp.newFolder("classes").toPath();
        Files.createDirectories(dir.resolve("static"));
        Files.write(dir.resolve("static/index.html"), "own-dir".getBytes(StandardCharsets.UTF_8));
        Path parentJar = jar("parent", entry("static/index.html", "shared-layer"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { dir.toUri().toURL() }, parent)) {
            assertEquals("own-dir", read(loader.getResource("static/index.html")));
        }
    }

    /** 事故回归锁(12-03):全面自身优先版本让嵌入式 Spring Boot 应用(ruoyi)拿到载荷自带的 logback.xml
     *  重初始化全 JVM 日志→池栈 35 车道桥接起不来。非 web 静态资源(日志配置等 JVM 级资源)必须仍 parent-first。 */
    @Test
    public void getResource_nonWebResourceStaysParentFirst() throws Exception {
        Path parentJar = jar("parent", entry("logback.xml", "host"), entry("config/app.yml", "host"), entry("META-INF/spring.factories", "host"));
        Path ownJar = jar("own", entry("logback.xml", "own"), entry("config/app.yml", "own"), entry("META-INF/spring.factories", "own"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            assertEquals("日志配置:父链(宿主 core)那份优先", "host", read(loader.getResource("logback.xml")));
            assertEquals("普通资源:父链优先", "host", read(loader.getResource("config/app.yml")));
            assertEquals("META-INF 非 resources 子树:父链优先", "host", read(loader.getResource("META-INF/spring.factories")));
        }
    }

    /** 自身优先命名空间覆盖 Spring 默认四位置(META-INF/resources/ 亦在其内)。 */
    @Test
    public void getResource_ownFirstCoversAllFourStaticLocations() throws Exception {
        Path parentJar = jar("parent", entry("static/a.html", "P"), entry("public/b.html", "P"),
                entry("resources/c.html", "P"), entry("META-INF/resources/d.html", "P"));
        Path ownJar = jar("own", entry("static/a.html", "O"), entry("public/b.html", "O"),
                entry("resources/c.html", "O"), entry("META-INF/resources/d.html", "O"));
        try (URLClassLoader parent = new URLClassLoader(new URL[] { parentJar.toUri().toURL() }, null);
             CustomClassLoader loader = new EcatClassLoader(new URL[] { ownJar.toUri().toURL() }, parent)) {
            for (String r : new String[] { "static/a.html", "public/b.html", "resources/c.html", "META-INF/resources/d.html" }) {
                assertEquals(r, "O", read(loader.getResource(r)));
            }
        }
    }

    // ---------- 夹具 ----------

    private static final String DUP_SOURCE = "package com.ecat.fixture;\npublic class Dup {\n}\n";

    private static final class Entry {
        final String name;
        final byte[] bytes;
        final boolean stored;

        Entry(String name, byte[] bytes) {
            this(name, bytes, false);
        }

        Entry(String name, byte[] bytes, boolean stored) {
            this.name = name;
            this.bytes = bytes;
            this.stored = stored;
        }
    }

    private static Entry entry(String name, String text) {
        return new Entry(name, text.getBytes(StandardCharsets.UTF_8));
    }

    /** 同名类各打一份进不同 jar(字节相同即可,以代码源区分来自哪个 jar)。 */
    private Entry dupClassEntry(String tag) throws Exception {
        Path dir = tmp.newFolder("cls-" + tag + "-" + System.nanoTime()).toPath();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Path src = dir.resolve("Dup.java");
        Files.write(src, DUP_SOURCE.getBytes(StandardCharsets.UTF_8));
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-d", dir.toString(), src.toString()));
        return new Entry("com/ecat/fixture/Dup.class", Files.readAllBytes(dir.resolve("com/ecat/fixture/Dup.class")));
    }

    private Path jar(String tag, Entry... entries) throws Exception {
        Path dir = tmp.newFolder("jar-" + tag + "-" + System.nanoTime()).toPath();
        Path jar = dir.resolve(tag + ".jar");
        Files.write(jar, jarBytes(tag, entries));
        return jar;
    }

    private static byte[] jarBytes(String tag, Entry... entries) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(bos)) {
            for (Entry e : entries) {
                ZipEntry ze = new ZipEntry(e.name);
                if (e.stored) {
                    CRC32 crc = new CRC32();
                    crc.update(e.bytes);
                    ze.setMethod(ZipEntry.STORED);
                    ze.setSize(e.bytes.length);
                    ze.setCrc(crc.getValue());
                }
                out.putNextEntry(ze);
                out.write(e.bytes);
                out.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    /** STORED 条目(宿主嵌读随机访问的前提,镜像生产 assembly compress=false)。 */
    private static Entry stored(String name, byte[] bytes) {
        return new Entry(name, bytes, true);
    }

    private static String read(URL url) throws Exception {
        try (InputStream in = url.openStream()) {
            return readAll(in);
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Set<String> readAllOf(List<URL> urls) throws Exception {
        Set<String> out = urls.stream().map(u -> {
            try {
                return read(u);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).collect(Collectors.toSet());
        return out;
    }
}
