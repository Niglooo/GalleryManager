package nigloo.gallerymanager.autodownloader;

import com.google.gson.JsonElement;
import nigloo.tool.Utils;
import nigloo.tool.gson.JsonHelper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;


public abstract class ArchiveDownloader extends Downloader {
    // https://pawchive.pw/api/swagger_schema
    private static final int PAGE_SIZE = 50; // Forced by the API
    private static final String POSTS_DETAIL_CACHE_KEY = "posts-detail";

    private final transient String originalProvider;

    protected ArchiveDownloader(String originalProvider) {
        this.originalProvider = originalProvider;
    }

    @Override
    protected void onStartDownload(DownloadSession session) throws Exception
    {
        session.setExtaInfo(POSTS_DETAIL_CACHE_KEY, new ConcurrentHashMap<>());
    }

    private String buildApiUrl(String path) {
        return "https://pawchive.pw/api/v1" + path;
    }

    private String buildPageUrl(String path) {
        return "https://pawchive.pw" + path;
    }

    @Override
    protected Iterator<Post> listPosts(DownloadSession session) throws Exception {
        return new ArchivePostIterator(session);
    }

    private class ArchivePostIterator extends BasePostIterator
    {
        private int nextPage = 0;
        private Iterator<Post> postsIt;

        public ArchivePostIterator(DownloadSession session) throws Exception {
            super(session);
            postsIt = Collections.emptyIterator();
            computeNextPost();
        }

        @Override
        protected Post findNextPost() throws Exception {
            if (postsIt.hasNext())
                return postsIt.next();

            if (nextPage == -1)
                return null;

            HttpRequest request = HttpRequest
                    .newBuilder()
                    .uri(new URI(buildApiUrl("/" + originalProvider + "/user/" + creatorId + "/posts?o=" + (nextPage * PAGE_SIZE))))
                    .GET()
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<JsonElement> response = session.send(request, JsonHelper.httpBodyHandler());

            if (response.body().getAsJsonArray().isEmpty()) {
                nextPage = -1;
                return null;
            }
            else {
                nextPage++;
            }

            postsIt = JsonHelper.stream(response.body().getAsJsonArray()).map(jPost -> {
                String postId = JsonHelper.followPath(jPost, "id");
                String postTitle = JsonHelper.followPath(jPost, "title");
                ZonedDateTime publishedDatetime = LocalDateTime.parse(JsonHelper.followPath(jPost, "published")).atZone(ZoneOffset.UTC);

                return Post.create(postId, postTitle, publishedDatetime, null);
            }).iterator();

            return findNextPost();
        }
    }

    // Not enough details in post detail from API (no difference between images and files)
    // Use the HTML instead
    private Element getPostDetail(DownloadSession session, Post post)
    {
        Map<String, Element> cache = session.getExtraInfo(POSTS_DETAIL_CACHE_KEY);
        return cache.computeIfAbsent(post.id(), postId -> {
            try
            {
                HttpRequest request = HttpRequest
                        .newBuilder()
                        .uri(new URI(buildPageUrl("/" + originalProvider + "/user/" + creatorId + "/post/" + postId)))
                        .GET()
                        .header("Accept", "text/html, */*")
                        .build();
                String html = session.send(request, BodyHandlers.ofString()).body();
                Element htmlPost = Jsoup.parse(html).getElementById("page");
                if (!htmlPost.select(".state-badge--preview").isEmpty()) {
                    throw new IllegalStateException("Post (%s) \"%s\" is preview only".formatted(post.id(), post.title()));
                }
                return htmlPost;
            }
            catch (URISyntaxException | IOException | InterruptedException e) {
                throw Utils.asRunTimeException(e);
            }
        });
    }

    private List<String> extractTags(Element htmlPost) {
        return htmlPost.select("#post-tags a").stream().map(Element::text).toList();
    }

    @Override
    protected CompletableFuture<List<PostImage>> listImages(DownloadSession session, Post post) {
        Element htmlPost = getPostDetail(session, post);
        Elements htmlImages = htmlPost.select(".post__files .post__thumbnail figure");
        List<String> tags = extractTags(htmlPost);

        List<PostImage> images = htmlImages
                .stream()
                .map(htmlImage -> {
                    Elements link = htmlImage.select("a");
                    String url = link.attr("href");
                    String imageFilename = link.attr("download");
                    String imageId = imageFilename;
                    return PostImage.create(imageId, imageFilename, url, tags);
                })
                .filter(image -> !image.filename().startsWith("cover."))
                .collect(Collectors.toCollection(ArrayList::new));

        if (!images.isEmpty() && images.stream().skip(1).anyMatch(images.getFirst()::equals)) {
            images.removeFirst();
        }

        return CompletableFuture.completedFuture(images);
    }

    @Override
    protected CompletableFuture<List<PostFile>> listFiles(DownloadSession session, Post post) {
        Element htmlPost = getPostDetail(session, post);
        Elements htmlFiles = htmlPost.select(".post__attachments .post__attachment");
        List<String> tags = extractTags(htmlPost);

        List<PostFile> files = htmlFiles.stream().map( htmlFile -> {
            Elements link = htmlFile.select("a");
            String url = link.attr("href");
            String filename = link.attr("download");
            String fileId = filename;
            return PostFile.create(fileId, filename, url, tags);
        }).toList();

        return CompletableFuture.completedFuture(files);
    }
}
