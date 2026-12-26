/*
 * ========================================================================
 *
 * Codehaus Cargo, copyright 2004-2011 Vincent Massol, 2012-2026 Ali Tokmen.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * ========================================================================
 */
package org.codehaus.cargo.website;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * Java application which generates the Codehaus Cargo Web site based on the Confluence wiki.
 */
public class WebsiteGenerator implements Runnable
{
    /**
     * Authorization string, Base64, for the API calls.
     */
    private static String confluenceAuthentication;

    /**
     * Wiki pages (original extracts)
     */
    private static Set<File> pages = Collections.synchronizedSet(new HashSet<File>());

    /**
     * All downloads, including attachments of pages (images, ZIP files, etc.).
     */
    private static Set<URL> downloads = Collections.synchronizedSet(new HashSet<URL>());

    /**
     * Blog post identifiers.
     */
    private static Map<String, String> blogpostIdentifiers =
        Collections.synchronizedMap(new HashMap<String, String>());

    /**
     * Any exceptions that happened during the asynchronous downloads.
     */
    private static Map<URL, Throwable> exceptions =
        Collections.synchronizedMap(new HashMap<URL, Throwable>());

    /**
     * Downloaded amount in bytes (regularly reset), to calculate speed.
     */
    private static long speed = 0;

    /**
     * Downloaded amount in bytes.
     */
    private static long size = 0;

    /**
     * Whether the download attachments.
     */
    private static final boolean DOWNLOAD_ATTACHMENTS =
        Boolean.parseBoolean(System.getProperty("cargo.downloadAttachments", "true"));

    /**
     * Multi-thread executor for parallel downloads.
     */
    private static final ScheduledThreadPoolExecutor CONTENT_DOWNLOADERS =
        new ScheduledThreadPoolExecutor(4);

    /**
     * Number of retries to Atlassian Confluence APIs.
     */
    private static final int NUMBER_RETRIES = 3;

    /**
     * Shared Java 11 HTTP client with redirect support for Confluence attachment CDNs.
     */
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(30))
        .build();

    /**
     * Fetches all paginated results from a Confluence v2 collection endpoint.
     * @param initialPath Initial relative path (e.g.,
     * {@code /wiki/api/v2/spaces/753666/pages?limit=250}).
     * @return Combined list of all result JSON objects across all pages.
     * @throws Exception If any API request fails.
     */
    private static JSONArray fetchAllResults(String initialPath) throws Exception
    {
        JSONArray allResults = new JSONArray();
        String nextPath = initialPath;

        while (nextPath != null)
        {
            HttpRequest request = HttpRequest.newBuilder(
                URI.create("https://codehaus-cargo.atlassian.net" + nextPath))
                    .header("Authorization", WebsiteGenerator.confluenceAuthentication)
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> response = HTTP_CLIENT.send(
                request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            // Only accept various HTTP 2xx responses
            if (response.statusCode() / 100 != 2)
            {
                throw new IOException(
                    "Failed GET " + nextPath + " (" + response.statusCode() + "): "
                        + response.body());
            }

            JSONObject json = new JSONObject(response.body());
            JSONArray results = json.getJSONArray("results");
            for (int i = 0; i < results.length(); i++)
            {
                JSONObject item = results.getJSONObject(i);
                if ("753666".equals(item.optString("spaceId")))
                {
                    allResults.put(item);
                }
            }

            JSONObject links = json.optJSONObject("_links");
            nextPath =
                (links != null && links.has("next")) ? links.getString("next") : null;
        }
        return allResults;
    }

    /**
     * Download the content and parse (i.e., generate the "full" HTML content)
     * @param args Not used.
     * @throws Exception If anything goes wrong.
     */
    public static void main(String[] args) throws Exception
    {
        String confluenceCredentialsPath = System.getProperty("cargo.confluenceCredentialsPath");
        if (confluenceCredentialsPath != null && confluenceCredentialsPath.trim().length() > 0)
        {
            try (InputStream input = new FileInputStream(confluenceCredentialsPath.trim()))
            {
                Properties confluenceCredentials = new Properties();
                confluenceCredentials.load(input);
                String userInfo =
                    confluenceCredentials.getProperty("cargo.confluence.username") + ":"
                        + confluenceCredentials.getProperty("cargo.confluence.apiKey");
                WebsiteGenerator.confluenceAuthentication = "Basic "
                    + Base64.getEncoder().encodeToString(
                        userInfo.getBytes(StandardCharsets.UTF_8));
            }
            download();
        }
        parse();
    }

    /**
     * Generate the file name from a page title.
     * @param title Page title.
     * @return Filename, i.e. the page title with various characters filtered out.
     * @throws UnsupportedEncodingException Should not be thrown.
     */
    private static String toFilename(String title) throws UnsupportedEncodingException
    {
        StringBuilder sb = new StringBuilder();
        for (char character : title.toCharArray())
        {
            if (character >= '0' && character <= '9'
                || character >= 'a' && character <= 'z'
                || character >= 'A' && character <= 'Z'
                || character == '.' || character == '-')
            {
                sb.append(character);
            }
            else
            {
                sb.append(' ');
            }
        }
        String result = sb.toString();
        while (result.contains("  "))
        {
            result = result.replace("  ", " ");
        }
        result = result.trim();
        return URLEncoder.encode(result, "UTF-8");
    }

    /**
     * Trigger the asynchronous download of content from the Wiki.
     * @throws Exception If anything goes wrong.
     */
    private static void download() throws Exception
    {
        long start = System.currentTimeMillis();

        File attachmentsDirectory = new File("target", "attachments");
        if (!attachmentsDirectory.isDirectory())
        {
            attachmentsDirectory.mkdirs();
        }
        File sourceDirectory = new File("target", "source");
        if (!sourceDirectory.isDirectory())
        {
            sourceDirectory.mkdirs();
        }
        File tempDirectory = new File("target", "temp");
        if (!tempDirectory.isDirectory())
        {
            tempDirectory.mkdirs();
        }
        JSONArray pages = fetchAllResults("/wiki/api/v2/spaces/753666/pages?limit=250");
        System.out.println("Found " + pages.length() + " pages to handle");
        for (int i = 0; i < pages.length(); i++)
        {
            WebsiteGenerator runnable = new WebsiteGenerator();
            String id = pages.getJSONObject(i).getString("id");
            runnable.url = new URL(
                "https://codehaus-cargo.atlassian.net/wiki/api/v2/pages/" + id + "?body-format=view");
            synchronized (downloads)
            {
                downloads.add(runnable.url);
            }
            Thread thread = new Thread(runnable);
            CONTENT_DOWNLOADERS.submit(thread);
        }

        JSONArray blogposts = fetchAllResults("/wiki/api/v2/spaces/753666/blogposts?limit=250");
        System.out.println("Found " + blogposts.length() + " blog posts to handle");
        for (int i = 0; i < blogposts.length(); i++)
        {
            String id = blogposts.getJSONObject(i).getString("id");
            blogpostIdentifiers.put(id,
                toFilename(blogposts.getJSONObject(i).getString("title")));
            WebsiteGenerator runnable = new WebsiteGenerator();
            runnable.url = new URL(
                "https://codehaus-cargo.atlassian.net/wiki/api/v2/blogposts/" + id + "?body-format=view");
            synchronized (downloads)
            {
                downloads.add(runnable.url);
            }
            Thread thread = new Thread(runnable);
            CONTENT_DOWNLOADERS.submit(thread);
        }

        blogpostIdentifiers.put("476119041", "Configuring+HTTP+2+for+Tomcat+8.5+and+above");

        if (DOWNLOAD_ATTACHMENTS)
        {
            String[] banners = new String[]
            {
                "cargo-banner-left.png",
                "cargo-banner-center.png",
                "cargo-banner-right.png"
            };
            for (String banner : banners)
            {
                URL attachmentUrl =
                    new URL("https://codehaus-cargo.atlassian.net/wiki/download/attachments/491540/" + banner);
                synchronized (downloads)
                {
                    if (!downloads.contains(attachmentUrl))
                    {
                        downloads.add(attachmentUrl);
                        WebsiteGenerator runnable = new WebsiteGenerator();
                        runnable.url = attachmentUrl;
                        Thread thread = new Thread(runnable);
                        CONTENT_DOWNLOADERS.submit(thread);
                    }
                }
            }
        }

        while (CONTENT_DOWNLOADERS.getCompletedTaskCount() < downloads.size())
        {
            Thread.sleep(5000);
            System.out.println("  - Completed " + CONTENT_DOWNLOADERS.getCompletedTaskCount() + "/"
                + downloads.size() + " tasks, " +  ((System.currentTimeMillis() - start) / 1000)
                + " seconds spent so far, approximate download speed since last message has been "
                + (WebsiteGenerator.speed / 1024 / 5) + " KB/s");
            WebsiteGenerator.speed = 0;
        }
        if (CONTENT_DOWNLOADERS.getCompletedTaskCount() < downloads.size())
        {
            throw new Exception("WARNING: Only completed " + CONTENT_DOWNLOADERS.getCompletedTaskCount()
                + " tasks out of " + downloads.size());
        }
        System.out.println(
            "All tasks complete, total downloaded: " + (WebsiteGenerator.size / 1024 / 1024) + " MB");
        for (File page : WebsiteGenerator.pages)
        {
            System.out.println("  - Wrote file " + page.getAbsolutePath());
        }
        if (exceptions.size() > 0)
        {
            for (HashMap.Entry<URL, Throwable> exception : exceptions.entrySet())
            {
                System.out.println("  - Pending exception for URL " + exception.getKey() + ": " + exception.getValue());
                exception.getValue().printStackTrace();
            }
            throw new Exception("Some files have failed download");
        }
        writeFile(new File(tempDirectory, "pages.json"), pages.toString(4));
        System.out.println(
            "Export completed, total time taken " + ((System.currentTimeMillis() - start) / 1000) + " seconds");
    }

    /**
     * Parse the content and generate the Web site.
     * @throws Exception If anything goes wrong.
     */
    private static void parse() throws Exception
    {
        System.out.println("Parsing files and generating Web site");
        File target = new File("target");
        File attachments = new File(target, "attachments");
        File classes = new File(target, "classes");
        JSONArray pages = new JSONArray(readFile(new File(target, "temp/pages.json")));
        Map<String, JSONObject> pageDetails = new HashMap<String, JSONObject>(pages.length());
        for (int i = 0; i < pages.length(); i++)
        {
            JSONObject page = pages.getJSONObject(i);
            pageDetails.put(page.getString("id"), page);
        }
        Map<String, List<String>> breadcrumbs = new HashMap<String, List<String>>();
        for (int i = 0; i < pages.length(); i++)
        {
            List<String> breadcrumb = new ArrayList<String>();
            JSONObject page = pages.getJSONObject(i);
            Object parent = page.get("parentId");
            while (parent != null && parent instanceof String)
            {
                JSONObject ancestor = pageDetails.get(parent.toString());
                breadcrumb.add(ancestor.getString("title"));
                parent = ancestor.get("parentId");
            }
            Collections.reverse(breadcrumb);
            breadcrumbs.put(toFilename(page.getString("title")), breadcrumb);
        }
        Files.copy(new File(classes, "blank.gif").toPath(),
            new File(attachments, "blank.gif").toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(new File(classes, "favicon.ico").toPath(),
            new File(attachments, "favicon.ico").toPath(), StandardCopyOption.REPLACE_EXISTING);
        writeFile(new File(attachments, "site.css"), readFile(new File(classes, "site.css")));
        File sourceDirectory = new File(target, "source");
        Files.copy(new File(classes, "search.html").toPath(),
            new File(sourceDirectory, "Search").toPath(), StandardCopyOption.REPLACE_EXISTING);
        String template = readFile(new File(target, "classes/cargo-template.html"));
        String navigation = readFile(new File(sourceDirectory, "Navigation"));
        template = template.replace("$navigation", navigation);
        for (File sourceFile : sourceDirectory.listFiles())
        {
            String name = sourceFile.getName();
            File file = new File(target, name + ".html");
            String value = readFile(sourceFile);
            value = value.replace("http://repo.maven", "https://repo.maven");
            value = value.replace("http://repo1.maven", "https://repo.maven");
            value = value.replaceAll(
                "<script type=\"syntaxhighlighter\"[^>]+><\\!\\[CDATA\\[", "<pre>");
            value = value.replace("]]></script>", "</pre>");
            value = value.replaceAll("<div id=\"jira-issues-\\d*\"", "<div");
            value = value.replaceAll("\\s+class=\"legacy-color-text-[^\"]+\"", "");
            value = value.replace(" style=\"text-decoration: none;\"", "");
            value = value.replace("<ol start=\"1\"", "<ol");
            value = value.replace("<span>", "");
            StringBuilder breadcrumbsSB = new StringBuilder();
            if (breadcrumbs.containsKey(name))
            {
                for (String breadcrumb : breadcrumbs.get(name))
                {
                    breadcrumbsSB.append("<a href=\"");
                    breadcrumbsSB.append(toFilename(breadcrumb));
                    breadcrumbsSB.append(".html\">");
                    breadcrumbsSB.append(breadcrumb);
                    breadcrumbsSB.append("</a> &gt; ");
                }
            }
            Document document = Jsoup.parse(template
                .replace("$name", name)
                .replace("$title", URLDecoder.decode(name, "UTF-8"))
                .replace("$breadcrumbs", breadcrumbsSB.toString())
                .replace("$value", value)
                .replaceAll("\\s*data-[^=\\s]+=\"[^\"]+\"", "")
                .replaceAll("\\s*id=\"refresh-[^\"]+\"", "").replace(" data-macro-id=\"\"", "")
                .replaceAll("(<\\w+)\\s+local-id=\"\\w+\"", "$1")
                .replace(" class=\"external-link\"", "").replace(" rel=\"nofollow\"", "")
                .replace(" class=\"conf-macro output-inline\"", "")
                .replace("<a href=\"http://java.sun.com\">java.sun.com</a>", "java.sun.com")
                .replace("<a href=\"http://java.io\">java.io</a>", "java.io")
                .replace("http://jira.codehaus.org/browse/CARGO-",
                    "https://codehaus-cargo.atlassian.net/browse/CARGO-")
                .replace("https://jira.codehaus.org/browse/CARGO-",
                    "https://codehaus-cargo.atlassian.net/browse/CARGO-")
                .replace(
                    "src=\"https://codehaus-cargo.semaphoreci.com/badges/",
                    "id=\"ci-status-image\" src=\"https://codehaus-cargo.semaphoreci.com/badges/")
                .replace(
                    "<div class=\"confluence-information-macro confluence-information-macro-note\">"
                    + "<span class=\"aui-icon aui-icon-small aui-iconfont-warning "
                    + "confluence-information-macro-icon\"></span><div "
                    + "class=\"confluence-information-macro-body\"><p>This page has been "
                    + "automatically generated by Cargo's build. Do not edit it directly as it'll "
                    + "be overwritten next time it's generated again.</p></div></div>", "")
                .replace(
                    "<div class=\"confluence-information-macro confluence-information-macro-note\">"
                    + "<span class=\"aui-icon aui-icon-small aui-iconfont-warning "
                    + "confluence-information-macro-icon\"></span><div "
                    + "class=\"confluence-information-macro-body\"><p>This page / section has been "
                    + "automatically generated by Cargo's build. Do not edit it directly as it'll "
                    + "be overwritten next time it's generated again.</p></div></div>", "")
                .replace(
                    "<div class=\"confluence-information-macro confluence-information-macro-note\">"
                    + "<span class=\"aui-icon aui-icon-small aui-iconfont-warning "
                    + "confluence-information-macro-icon\"> </span><div "
                    + "class=\"confluence-information-macro-body\"><p>This page / section has been "
                    + "automatically generated by Cargo's build. Do not edit it directly as it'll "
                    + "be overwritten next time it's generated again.</p></div></div>", ""));

            // Allow certain characters (dots, equal signs, etc.) act as whitespace in
            // <code> elements inside tables, so page widths remain "reasonable"
            for (Element table : document.getElementsByClass("confluenceTable"))
            {
                for (Element code : table.getElementsByTag("code"))
                {
                    String codeHtml = code.html();
                    if (!codeHtml.contains("<"))
                    {
                        code.html(codeHtml
                            .replace(".", ".<wbr>")
                            .replace(".<wbr>*", ".")
                            .replace(".<wbr>.<wbr>.<wbr>", "...")
                            .replace("(", "<wbr>(")
                            .replace("=", "=<wbr>")
                            .replace("&gt;", "&gt;<wbr>")
                            .replace("&lt;/", "<wbr>&lt;/"));
                    }
                }
            }

            for (Element jim : new ArrayList<Element>(
                document.getElementsByClass("jim-sortable-dark-layout")))
            {
                jim.remove();
            }
            for (Element refresh : new ArrayList<Element>(
                document.getElementsByClass("refresh-issues-bottom")))
            {
                refresh.remove();
            }
            for (Element refresh : new ArrayList<Element>(
                document.getElementsByClass("refresh-macro")))
            {
                refresh.remove();
            }

            writeFile(file, document.html()
                .replaceAll("(?s)[\\r\\n\\s]*<p>[\\r\\n\\s]*</p>", "")
                .replace("<p>&nbsp; <a", "<p><a")
                .replace("&nbsp;<code>", " <code>")
                .replace("<code><wbr>", "<code>")
                .replace("<wbr></code>", "</code>")
                .replace("\u201C", "\"")
                .replace("\u201D", "\"")
                .replace("\u2019", "'"));
            System.out.println("  - Wrote file " + file.getAbsolutePath());
        }
        System.out.println("Parsing complete");
    }

    /**
     * Helper function to read a file.
     * @param f File name.
     * @return File contents.
     * @throws IOException If anything goes wrong reading the file.
     */
    private static String readFile(File f) throws IOException
    {
        byte[] bytes = Files.readAllBytes(f.toPath());
        return new String(bytes, Charset.forName("UTF-8"));
    }

    /**
     * Helper function to read a file.
     * @param f File name.
     * @param value File contents.
     * @throws IOException If anything goes wrong reading the file.
     */
    private static void writeFile(File f, String value) throws IOException
    {
        try (PrintWriter writer = new PrintWriter(f, "UTF-8"))
        {
            writer.write(value.replace("\r\n", "\n").replace("\n\r", "\n").replace("\r", "\n").replace("\n", "\r\n"));
        }
    }

    /**
     * URL being downloaded by the asynchronous downloader.
     */
    private URL url;

    /**
     * Perform the download action. If anything goes wrong, the associated exception is added to the
     * {@link WebsiteGenerator#exceptions} map.
     */
    @Override
    public void run()
    {
        boolean tryWithAuthentication = true;
        try
        {
            String value = "";
            for (int i = 0; i < WebsiteGenerator.NUMBER_RETRIES; i++)
            {
                try
                {
                    HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(url.toURI())
                        .timeout(Duration.ofSeconds(60))
                        .GET();
                    if (tryWithAuthentication)
                    {
                        reqBuilder.header("Authorization", WebsiteGenerator.confluenceAuthentication);
                    }

                    HttpResponse<byte[]> response =
                        HTTP_CLIENT.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
                    int status = response.statusCode();

                    if (status == 401)
                    {
                        if (tryWithAuthentication)
                        {
                            tryWithAuthentication = false;
                            continue;
                        }
                        else
                        {
                            // 401 won't fix itself by retrying
                            throw new IllegalStateException("Got error 401 after " + i + " retries");
                        }
                    }
                    // Only accept various HTTP 2xx responses
                    if (status / 100 != 2)
                    {
                        throw new IOException(
                            "Server returned HTTP response code: " + status + " for URL: " + url);
                    }

                    byte[] body = response.body();
                    String filePath = url.getPath();
                    filePath = filePath.substring(filePath.lastIndexOf('/'));
                    filePath = URLDecoder.decode(filePath, "UTF-8");
                    File file = new File("target");
                    if ("body-format=view".equals(url.getQuery()))
                    {
                        file = new File(file, "temp");
                    }
                    else
                    {
                        file = new File(file, "attachments");
                    }
                    file = new File(file, filePath);
                    Files.write(file.toPath(), body);
                    WebsiteGenerator.speed += body.length;
                    WebsiteGenerator.size += body.length;

                    if ("body-format=view".equals(url.getQuery()))
                    {
                        value = readFile(file);
                    }
                    break;
                }
                catch (IOException e)
                {
                    if (i == WebsiteGenerator.NUMBER_RETRIES - 1)
                    {
                        throw new IllegalStateException("Failed after " + i + " retries", e);
                    }
                    Thread.sleep(ThreadLocalRandom.current().nextInt(5000, 15000));
                }
            }

            if (!value.isEmpty())
            {
                JSONObject result = new JSONObject(value);
                value = result.getJSONObject("body").getJSONObject("view").getString("value");

                Pattern pattern = Pattern.compile("<span [^>]*class=\"logoBlock\"[^>]*>(.*?)<\\/span>", Pattern.DOTALL);
                Matcher matcher = pattern.matcher(value);
                value = matcher.replaceAll("");

                // Atlassian replaced most emojis with UTF-8 on December 2022, but forgot some
                value = value.replace(":cross_mark:", "\u274C");
                value = value.replace(":check_mark:", "\u2705");
                value = value.replace(":green_star:", "\u2B50");
                value = value.replaceAll("<img [^>]*alt=\"\\(thumbs up\\)\"[^>]*>", "\uD83D\uDC4D");
                value = value.replaceAll("<img [^>]*alt=\"\\(thumbs down\\)\"[^>]*>", "\uD83D\uDC4E");

                // The Home page is special
                value = value.replace("href='/wiki/spaces/CARGO'", "href='Home.html'");
                value = value.replace("href=\"/wiki/spaces/CARGO\"", "href=\"Home.html\"");

                // Ignore Gravatar images
                value = value.replaceAll("<img [^>]*src=\"https://secure.gravatar.com/avatar/[^\"]*\"[^>]*>", "");

                pattern = Pattern.compile("href=\"[^\"]*/wiki/[^\"]+/CARGO/[^\"]+\"|href='[^\']*/wiki/[^\']+/CARGO/[^']+'");
                matcher = pattern.matcher(value);
                int start = 0;
                StringBuilder sb = new StringBuilder();
                while (matcher.find())
                {
                    sb.append(value.substring(start, matcher.start()));
                    sb.append("href=\"");
                    String filename = value.substring(matcher.start() + 6, matcher.end() - 1);
                    if (filename.startsWith("/wiki/spaces/CARGO/pages/"))
                    {
                        String identifier = filename.substring(0, filename.lastIndexOf('/'));
                        identifier = identifier.substring(identifier.lastIndexOf('/') + 1);
                        if (identifier.matches("-?\\d+"))
                        {
                            boolean found = false;
                            URL pageUrl =
                                new URL("https://codehaus-cargo.atlassian.net/wiki/api/v2/pages/" + identifier + "?body-format=view");
                            synchronized (downloads)
                            {
                                found = downloads.contains(pageUrl);
                                if (!found)
                                {
                                    downloads.add(pageUrl);
                                }
                            }
                            if (!found)
                            {
                                System.out.println("    => Found new page to handle: " + pageUrl);
                                WebsiteGenerator runnable = new WebsiteGenerator();
                                runnable.url = pageUrl;
                                Thread thread = new Thread(runnable);
                                CONTENT_DOWNLOADERS.submit(thread);
                            }
                        }
                    }
                    filename = filename.substring(filename.lastIndexOf('/') + 1);
                    int hash = filename.indexOf('#');
                    String anchor = "";
                    if (hash != -1)
                    {
                        anchor = filename.substring(hash);
                        filename = filename.substring(0, hash);
                    }
                    if ("overview".equals(filename))
                    {
                        filename = "Home";
                    }
                    if (blogpostIdentifiers.containsKey(filename))
                    {
                        filename = blogpostIdentifiers.get(filename);
                    }
                    filename = filename.replace("%21", "").replace("%2C", "").replace("%3A", "");
                    sb.append(filename);
                    sb.append(".html");
                    sb.append(anchor);
                    sb.append("\"");
                    start = matcher.end();
                }
                sb.append(value.substring(start));
                value = sb.toString();

                pattern = Pattern.compile(
                    "href=\"(https://codehaus-cargo.atlassian.net)?/wiki/download/attachments/(\\d+/)?[^\"]+\"|"
                    + "href='(https://codehaus-cargo.atlassian.net)?/wiki/download/attachments/(\\d+/)?[^']+'");
                matcher = pattern.matcher(value);
                start = 0;
                sb = new StringBuilder();
                while (matcher.find())
                {
                    sb.append(value.substring(start, matcher.start()));
                    sb.append("href=\"attachments");
                    String attachment = value.substring(matcher.start() + 6, matcher.end() - 1);
                    if (attachment.startsWith("/"))
                    {
                        attachment = "https://codehaus-cargo.atlassian.net" + attachment;
                    }
                    if (DOWNLOAD_ATTACHMENTS)
                    {
                        URL attachmentUrl = new URL(attachment);
                        synchronized (downloads)
                        {
                            if (!downloads.contains(attachmentUrl))
                            {
                                downloads.add(attachmentUrl);
                                WebsiteGenerator runnable = new WebsiteGenerator();
                                runnable.url = attachmentUrl;
                                Thread thread = new Thread(runnable);
                                CONTENT_DOWNLOADERS.submit(thread);
                            }
                        }
                    }
                    int questionMark = attachment.lastIndexOf('?');
                    if (questionMark != -1)
                    {
                        sb.append(attachment.substring(attachment.lastIndexOf('/'), questionMark));
                    }
                    else
                    {
                        sb.append(attachment.substring(attachment.lastIndexOf('/')));
                    }
                    sb.append("\"");
                    start = matcher.end();
                }
                sb.append(value.substring(start));
                value = sb.toString();

                pattern = Pattern.compile("href=\"\\s*/wiki/[^\"]+\"|href='\\s*/wiki/[^']+'");
                matcher = pattern.matcher(value);
                start = 0;
                sb = new StringBuilder();
                while (matcher.find())
                {
                    sb.append(value.substring(start, matcher.start()));
                    sb.append("href=\"https://codehaus-cargo.atlassian.net");
                    sb.append(value.substring(matcher.start() + 6, matcher.end() - 1).trim());
                    sb.append("\"");
                    start = matcher.end();
                }
                sb.append(value.substring(start));
                value = sb.toString();

                pattern = Pattern.compile("src=\"[^\"]+\"|src='[^']+'");
                matcher = pattern.matcher(value);
                start = 0;
                sb = new StringBuilder();
                while (matcher.find())
                {
                    sb.append(value.substring(start, matcher.start()));
                    sb.append("src=\"");
                    String attachment = value.substring(matcher.start() + 5, matcher.end() - 1);
                    if (!attachment.startsWith("https://codehaus-cargo.semaphoreci.com")
                        && !attachment.startsWith("https://codehaus-cargo.atlassian.net/wiki/download/thumbnails"))
                    {
                        sb.append("attachments/");
                        attachment = attachment.replace("&amp;", "&");
                        if ("http://www.codehaus.org/newtest.gif".equals(attachment))
                        {
                            attachment = "blank.gif";
                        }
                        else if (attachment.startsWith("/"))
                        {
                            attachment = "https://codehaus-cargo.atlassian.net" + attachment;
                        }
                        int questionMark = attachment.indexOf('?');
                        if (questionMark != -1)
                        {
                            attachment = attachment.substring(0, questionMark);
                        }
                        if (attachment.endsWith("default.png"))
                        {
                            attachment = "blank.gif";
                        }
                        if (!attachment.endsWith("blank.gif"))
                        {
                            URL attachmentUrl = new URL(attachment);
                            synchronized (downloads)
                            {
                                if (!downloads.contains(attachmentUrl))
                                {
                                    downloads.add(attachmentUrl);
                                    WebsiteGenerator runnable = new WebsiteGenerator();
                                    runnable.url = attachmentUrl;
                                    Thread thread = new Thread(runnable);
                                    CONTENT_DOWNLOADERS.submit(thread);
                                }
                            }
                        }
                        attachment = attachment.substring(attachment.lastIndexOf('/') + 1);
                    }
                    sb.append(attachment);
                    sb.append("\"");
                    start = matcher.end();
                }
                sb.append(value.substring(start));
                value = sb.toString();

                File page = new File("target/source", toFilename(result.getString("title")));
                if (value.contains("https://codehaus-cargo.atlassian.net/wiki/pages/resumedraft.action"))
                {
                    throw new IllegalArgumentException("Page " + result.getString("title") + " contains a draft link");
                }
                writeFile(page, value);
                pages.add(page);
            }
        }
        catch (Throwable t)
        {
            exceptions.put(url, t);
        }
    }
}
