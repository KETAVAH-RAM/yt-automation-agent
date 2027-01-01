package com.ytagent.youtube;

import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.http.FileContent;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.youtube.YouTube;
import com.google.api.services.youtube.YouTubeScopes;
import com.google.api.services.youtube.model.Video;
import com.google.api.services.youtube.model.VideoSnippet;
import com.google.api.services.youtube.model.VideoStatus;
import com.ytagent.Config;
import com.ytagent.util.Log;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Uploads through the official YouTube Data API using OAuth (Desktop app client, free). */
public final class YouTubeUploader {
    private static final JsonFactory JSON = GsonFactory.getDefaultInstance();
    private static final List<String> SCOPES = List.of(YouTubeScopes.YOUTUBE_UPLOAD);

    private YouTubeUploader() {}

    public static Credential authorize() throws IOException {
        Config c = Config.get();
        Path secrets = c.path("YOUTUBE_CLIENT_SECRET", "client_secret.json");
        if (!Files.exists(secrets)) {
            throw new IllegalStateException("Missing " + secrets + ". In Google Cloud Console enable "
                    + "'YouTube Data API v3', create an OAuth client of type 'Desktop app', download the JSON "
                    + "and save it as client_secret.json in the project folder.");
        }
        GoogleClientSecrets cs;
        try (Reader r = Files.newBufferedReader(secrets)) {
            cs = GoogleClientSecrets.load(JSON, r);
        }
        GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(new NetHttpTransport(), JSON, cs, SCOPES)
                .setDataStoreFactory(new FileDataStoreFactory(c.dataDir().resolve("youtube-oauth").toFile()))
                .setAccessType("offline")
                .build();
        LocalServerReceiver receiver = new LocalServerReceiver.Builder().setPort(8788).build();
        return new AuthorizationCodeInstalledApp(flow, receiver).authorize("user");
    }

    /** @return the uploaded YouTube video id */
    public static String upload(Path video, String title, String description, List<String> tags,
                                Path thumbnail, String privacy) throws IOException {
        return upload(video, title, description, tags, thumbnail, privacy, Config.get().str("LANGUAGE", "en"));
    }

    /** @param language the video's own language code (hi, te, ...), so language versions are indexed correctly */
    public static String upload(Path video, String title, String description, List<String> tags,
                                Path thumbnail, String privacy, String language) throws IOException {
        Config c = Config.get();
        YouTube yt = new YouTube.Builder(new NetHttpTransport(), JSON, authorize())
                .setApplicationName("yt-automation-agent").build();

        VideoSnippet snippet = new VideoSnippet()
                .setTitle(title.length() > 100 ? title.substring(0, 100) : title)
                .setDescription(description.length() > 5000 ? description.substring(0, 5000) : description)
                .setTags(tags.size() > 30 ? tags.subList(0, 30) : tags)
                .setCategoryId(c.str("YOUTUBE_CATEGORY_ID", "22"))
                .setDefaultLanguage(language)
                .setDefaultAudioLanguage(language);
        VideoStatus status = new VideoStatus()
                .setPrivacyStatus(privacy)
                .setSelfDeclaredMadeForKids(false)
                .setContainsSyntheticMedia(true);
        Video meta = new Video().setSnippet(snippet).setStatus(status);

        YouTube.Videos.Insert insert = yt.videos().insert(List.of("snippet", "status"), meta,
                new FileContent("video/mp4", video.toFile()));
        insert.getMediaHttpUploader().setDirectUploadEnabled(false);
        String id = insert.execute().getId();

        if (thumbnail != null && Files.exists(thumbnail)) {
            try {
                yt.thumbnails().set(id, new FileContent("image/jpeg", thumbnail.toFile())).execute();
            } catch (IOException e) {
                // Custom thumbnails need a phone-verified channel; the upload itself still succeeded.
                Log.warn("upload", "Thumbnail not set: " + e.getMessage());
            }
        }
        return id;
    }
}
