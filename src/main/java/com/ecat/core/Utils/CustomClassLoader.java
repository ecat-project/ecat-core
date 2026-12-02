/*
 * Copyright (c) 2026 ECAT Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ecat.core.Utils;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import com.ecat.core.Utils.loader.LaunchedURLClassLoader;


/**
 * 自定义类加载器
 * @author coffee
 */
public class CustomClassLoader extends LaunchedURLClassLoader{


    // /**
    //  * 支持 nested jar 加载的构造方法
    //  * @param mainJarPath 主JAR文件的路径
    //  * @param parent 父类加载器
    //  * @throws IOException 加载JAR时发生IO异常
    //  */
    // public CustomClassLoader(String mainJarPath, ClassLoader parent) throws IOException {
    //     super(mainJarPath, parent);
    // }

    /**
     * 普通加载，不支持嵌套JAR加载的构造方法
     * @param urls JAR文件的URL数组
     * @param classLoader 父类加载器
     */
    public CustomClassLoader(URL[] urls, ClassLoader classLoader) throws IOException  {
        super(urls, classLoader);
    }

    /**
     * web 静态资源查找自身 URL 优先、父链兜底;其余资源与全部类查找仍 parent-first。
     *
     * <p>为什么只限 web 静态资源命名空间(Spring Boot 默认四位置 classpath:/static/ /public/ /resources/
     * /META-INF/resources/):被依赖集成装在所有叶子集成共享的 ecat-dependent 层,叶子自己 jar 里的
     * static/index.html 会被共享层顶替(全量 dev 车道实录:core-api 管理台首页被 ruoyi SPA 壳顶替、
     * ruoyi 应用首页反过来被 core-api 顶替)——这类「取第一个」的静态页查找必须先看自己 jar。
     * 范围不能是全部资源:嵌入式 Spring Boot 应用(如桥接拉起的 ruoyi)启动时按自己类加载器找
     * logback*.xml 重初始化整个 JVM 的日志,若全面自身优先它会拿到载荷自带的日志配置(池栈实测:
     * 写 /data/EcatSmartStationManagementPlatform/... 失败→应用起不来→桥接失败→35 车道阻塞;
     * 起得来的车道上全 JVM 日志被换掉→集成日志不再进 app.log);parent-first 则先拿到宿主 core 的
     * 日志配置=无害重载。复数 getResources 不动(枚举父链+自身,classpath* 扫描需要全部)。</p>
     */
    @Override
    public URL getResource(String name) {
        if (!isOwnFirstResource(name)) {
            return super.getResource(name);
        }
        URL url = findResource(name);
        return url != null ? url : super.getResource(name);
    }

    /** 自身优先只作用的命名空间:Spring Boot ClassPathResourceLocation 默认四位置。 */
    private static final String[] OWN_FIRST_RESOURCE_PREFIXES = {"static/", "public/", "resources/", "META-INF/resources/"};

    private static boolean isOwnFirstResource(String name) {
        for (String prefix : OWN_FIRST_RESOURCE_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 静态方法：解析指定JAR文件中lib目录下的所有JAR，返回它们的URL数组
     * @param jarPath JAR文件的路径
     * @return 嵌套JAR的URL数组，若没有则返回空数组
     * @throws IOException 当JAR文件无法打开或读取时抛出
     */
    public static URL[] getLibJarUrls(String jarPath) throws IOException {
        List<URL> libUrls = new ArrayList<>();
        File jarFile = new File(jarPath);
        
        // 验证JAR文件是否存在
        if (!jarFile.exists() || !jarFile.isFile()) {
            throw new IOException("JAR文件不存在或不是有效的文件: " + jarPath);
        }

        // 打开JAR文件并遍历所有条目
        try (JarFile jar = new JarFile(jarFile)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                
                // 筛选出lib目录下的JAR文件（排除目录本身）
                if (!entry.isDirectory() && entryName.startsWith("lib/") && entryName.endsWith(".jar")) {
                    // 构建嵌套JAR的URL（格式：jar:file:/path/to/main.jar!/lib/dependency.jar）
                    String nestedJarUrl = "jar:file:" + jarFile.getAbsolutePath() + "!/" + entryName + "!/";
                    try {
                        libUrls.add(new URL(nestedJarUrl));
                    } catch (MalformedURLException e) {
                        // 理论上不会发生，因为URL格式是严格构造的
                        throw new IOException("无效的嵌套JAR URL: " + nestedJarUrl, e);
                    }
                }
            }
        }

        // 转换为URL数组并返回（空列表会返回空数组）
        return libUrls.toArray(new URL[0]);
    }


}

