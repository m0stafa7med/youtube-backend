package com.mostafa.youtubeclone.service;

import com.mostafa.youtubeclone.dto.CommentDto;
import com.mostafa.youtubeclone.dto.UploadVideoResponseDto;
import com.mostafa.youtubeclone.dto.VideoDto;
import com.mostafa.youtubeclone.model.Comment;
import com.mostafa.youtubeclone.model.User;
import com.mostafa.youtubeclone.model.Video;
import com.mostafa.youtubeclone.model.VideoStatus;
import com.mostafa.youtubeclone.repository.VideoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;


@Service
@RequiredArgsConstructor
public class VideoService {

    private final FileStorageService fileStorageService;
    private final VideoRepository videoRepository;
    private final UserService userService;
    private final NotificationService notificationService;
    private final MongoTemplate mongoTemplate;

    @Value("${upload.max-videos-per-user:50}")
    private int maxVideosPerUser;

    public UploadVideoResponseDto uploadVideo(MultipartFile multipartFile) {
        fileStorageService.validateVideoFile(multipartFile);

        User currentUser = userService.getCurrentUser();
        long userVideoCount = videoRepository.countByUserId(currentUser.getId());
        if (userVideoCount >= maxVideosPerUser) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Upload limit reached. Maximum " + maxVideosPerUser + " videos per user.");
        }

        String videoUrl = fileStorageService.uploadVideo(multipartFile);
        var video = new Video();
        video.setVideoUrl(videoUrl);
        video.setCreatedAt(LocalDateTime.now());
        video.setUserId(currentUser.getId());
        video.setSubscribersNotified(false);

        var savedVideo = videoRepository.save(video);
        return new UploadVideoResponseDto(savedVideo.getId(), savedVideo.getVideoUrl());
    }

    public VideoDto editVideo(VideoDto videoDto) {
        var savedVideo = getVideoById(videoDto.getId());
        assertOwner(savedVideo, userService.getCurrentUser(), "edit");

        savedVideo.setTitle(videoDto.getTitle());
        savedVideo.setDescription(videoDto.getDescription());
        savedVideo.setTags(videoDto.getTags());
        savedVideo.setThumbnailUrl(videoDto.getThumbnailUrl());
        savedVideo.setVideoStatus(videoDto.getVideoStatus());
        savedVideo.setCategory(videoDto.getCategory());
        savedVideo.setUpdatedAt(LocalDateTime.now());

        // Only write the edited fields so concurrent like/view/comment updates are not overwritten
        Update update = new Update()
                .set("title", savedVideo.getTitle())
                .set("description", savedVideo.getDescription())
                .set("tags", savedVideo.getTags())
                .set("thumbnailUrl", savedVideo.getThumbnailUrl())
                .set("videoStatus", savedVideo.getVideoStatus())
                .set("category", savedVideo.getCategory())
                .set("updatedAt", savedVideo.getUpdatedAt());
        mongoTemplate.updateFirst(byId(savedVideo.getId()), update, Video.class);

        boolean isPublished = videoDto.getTitle() != null && !videoDto.getTitle().isBlank()
                && videoDto.getVideoStatus() != VideoStatus.PRIVATE;
        if (isPublished && claimSubscriberNotification(savedVideo.getId())) {
            savedVideo.setSubscribersNotified(true);
            notificationService.notifySubscribers(
                    savedVideo.getUserId(),
                    savedVideo.getId(),
                    videoDto.getTitle(),
                    videoDto.getThumbnailUrl()
            );
        }

        return mapToVideoDto(savedVideo);
    }

    /**
     * Atomically flips subscribersNotified from false to true. Returns true only for the one call
     * that flipped it, so subscribers are notified once, the first time the video is published.
     * Videos created before the flag existed (null) were already announced and are skipped.
     */
    private boolean claimSubscriberNotification(String videoId) {
        Query query = Query.query(Criteria.where("id").is(videoId).and("subscribersNotified").is(false));
        return mongoTemplate.updateFirst(query, new Update().set("subscribersNotified", true), Video.class)
                .getModifiedCount() > 0;
    }

    private Query byId(String videoId) {
        return Query.query(Criteria.where("id").is(videoId));
    }

    private void incrementCounter(String videoId, String field, int delta) {
        mongoTemplate.updateFirst(byId(videoId), new Update().inc(field, delta), Video.class);
    }

    public String uploadThumbnail(MultipartFile file, String videoId) {
        fileStorageService.validateThumbnailFile(file);

        var savedVideo = getVideoById(videoId);
        assertOwner(savedVideo, userService.getCurrentUser(), "change the thumbnail of");

        // Delete old thumbnail if replacing
        if (savedVideo.getThumbnailUrl() != null) {
            fileStorageService.deleteFile(savedVideo.getThumbnailUrl());
        }

        String thumbnailUrl = fileStorageService.uploadThumbnail(file);
        savedVideo.setThumbnailUrl(thumbnailUrl);

        mongoTemplate.updateFirst(byId(videoId), new Update().set("thumbnailUrl", thumbnailUrl), Video.class);
        return thumbnailUrl;
    }

    private void assertOwner(Video video, User user, String action) {
        if (!Objects.equals(video.getUserId(), user.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You are not authorized to " + action + " this video");
        }
    }

    Video getVideoById(String videoId) {
        return videoRepository.findById(videoId)
                .orElseThrow(() -> new IllegalArgumentException("Cannot find video by id - " + videoId));
    }

    public VideoDto getVideoDetails(String videoId) {
        Video savedVideo = getVideoById(videoId);

        increaseVideoCount(savedVideo);
        if (SecurityContextHolder.getContext().getAuthentication() != null
                && SecurityContextHolder.getContext().getAuthentication().getPrincipal() instanceof Jwt) {
            try {
                userService.addVideoToHistory(videoId);
            } catch (IllegalArgumentException e) {
                // User authenticated but not registered yet — skip history tracking
            }
        }

        return mapToVideoDto(savedVideo);
    }

    private void increaseVideoCount(Video savedVideo) {
        incrementCounter(savedVideo.getId(), "viewCount", 1);
        savedVideo.incrementViewCount(); // reflect the increment in the response without re-reading
    }

    public VideoDto likeVideo(String videoId) {
        getVideoById(videoId); // 404-style error if the video does not exist
        toggleReaction(videoId, "likedVideos", "likes", "disLikedVideos", "disLikes");
        return mapToVideoDto(getVideoById(videoId));
    }

    public VideoDto disLikeVideo(String videoId) {
        getVideoById(videoId);
        toggleReaction(videoId, "disLikedVideos", "disLikes", "likedVideos", "likes");
        return mapToVideoDto(getVideoById(videoId));
    }

    /**
     * Toggles a like/dislike. Every counter change is tied to an atomic add/remove on the user's
     * set, so concurrent requests (double clicks, several users at once) can't lose or double-count.
     */
    private void toggleReaction(String videoId, String userField, String counter,
                                String oppositeUserField, String oppositeCounter) {
        String userId = userService.getCurrentUser().getId();

        if (userService.pullIfPresent(userId, userField, videoId)) {
            incrementCounter(videoId, counter, -1);
            return;
        }
        if (userService.addToSetIfAbsent(userId, userField, videoId)) {
            incrementCounter(videoId, counter, 1);
        }
        if (userService.pullIfPresent(userId, oppositeUserField, videoId)) {
            incrementCounter(videoId, oppositeCounter, -1);
        }
    }

    private VideoDto mapToVideoDto(Video videoById) {
        String userFullName = null;
        String userPicture = null;

        if (videoById.getUserId() != null) {
            try {
                User videoOwner = userService.getUserById(videoById.getUserId());
                userFullName = videoOwner.getFullName();
                userPicture = videoOwner.getPicture();
            } catch (IllegalArgumentException e) {
                // User not found, leave as null
            }
        }

        return VideoDto.builder()
                .id(videoById.getId())
                .videoUrl(videoById.getVideoUrl())
                .thumbnailUrl(videoById.getThumbnailUrl())
                .title(videoById.getTitle())
                .description(videoById.getDescription())
                .tags(videoById.getTags())
                .videoStatus(videoById.getVideoStatus())
                .likeCount(videoById.getLikes().get())
                .dislikeCount(videoById.getDisLikes().get())
                .viewCount(videoById.getViewCount().get())
                .createdAt(videoById.getCreatedAt())
                .duration(videoById.getDuration())
                .category(videoById.getCategory())
                .userId(videoById.getUserId())
                .userFullName(userFullName)
                .userPicture(userPicture)
                .build();
    }

    public void addComment(String videoId, CommentDto commentDto) {
        Video video = getVideoById(videoId);
        User currentUser = userService.getCurrentUser();
        Comment comment = new Comment();
        comment.setId(UUID.randomUUID().toString());
        comment.setText(commentDto.getCommentText());
        comment.setAuthorId(currentUser.getId());
        comment.setCreatedAt(LocalDateTime.now());

        mongoTemplate.updateFirst(byId(video.getId()), new Update().push("comments", comment), Video.class);

        notificationService.notifyVideoActivity(video.getUserId(), currentUser, "NEW_COMMENT",
                "commented on your video", video.getId(), video.getThumbnailUrl(), comment.getText());
    }

    public List<CommentDto> getAllComments(String videoId) {
        Video video = getVideoById(videoId);
        List<Comment> commentList = video.getComments();

        return commentList.stream().map(this::mapToCommentDto).toList();
    }

    private CommentDto mapToCommentDto(Comment comment) {
        CommentDto commentDto = new CommentDto();
        commentDto.setId(comment.getId());
        commentDto.setCommentText(comment.getText());
        commentDto.setAuthorId(comment.getAuthorId());
        commentDto.setCreatedAt(comment.getCreatedAt());
        commentDto.setParentCommentId(comment.getParentCommentId());

        if (comment.getAuthorId() != null) {
            try {
                User author = userService.getUserById(comment.getAuthorId());
                commentDto.setAuthorFullName(author.getFullName());
                commentDto.setAuthorPicture(author.getPicture());
            } catch (IllegalArgumentException e) {
                // Author not found, leave as null
            }
        }

        if (comment.getReplies() != null && !comment.getReplies().isEmpty()) {
            commentDto.setReplies(comment.getReplies().stream().map(this::mapToCommentDto).toList());
        }

        return commentDto;
    }

    public List<VideoDto> getAllVideos() {
        return videoRepository.findAll().stream().map(this::mapToVideoDto).toList();
    }

    public Page<VideoDto> getAllVideos(int page, int size, String sort, String category) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, sort));

        Page<Video> videoPage;
        if (category != null && !category.isEmpty()) {
            videoPage = videoRepository.findByCategory(category, pageable);
        } else {
            videoPage = videoRepository.findAll(pageable);
        }

        return videoPage.map(this::mapToVideoDto);
    }

    public Page<VideoDto> searchVideos(String query, int page, int size) {
        Pageable pageable = PageRequest.of(page, size);
        Page<Video> videoPage = videoRepository.findByTitleContainingIgnoreCaseOrDescriptionContainingIgnoreCase(
                query, query, pageable);
        return videoPage.map(this::mapToVideoDto);
    }

    public List<VideoDto> getTrendingVideos() {
        List<Video> allVideos = videoRepository.findAll();
        return allVideos.stream()
                .sorted((v1, v2) -> Integer.compare(v2.getViewCount().get(), v1.getViewCount().get()))
                .limit(20)
                .map(this::mapToVideoDto)
                .toList();
    }

    public void deleteVideo(String videoId) {
        Video video = getVideoById(videoId);
        User currentUser = userService.getCurrentUser();

        assertOwner(video, currentUser, "delete");

        if (video.getVideoUrl() != null) {
            fileStorageService.deleteFile(video.getVideoUrl());
        }
        if (video.getThumbnailUrl() != null) {
            fileStorageService.deleteFile(video.getThumbnailUrl());
        }

        videoRepository.deleteById(videoId);
    }

    public void deleteComment(String videoId, String commentId) {
        Video video = getVideoById(videoId);
        User currentUser = userService.getCurrentUser();

        Comment commentToDelete = findComment(video.getComments(), commentId);
        assertCommentAuthor(commentToDelete, currentUser, "delete");

        removeComment(video.getComments(), commentId);
        saveComments(video);
    }

    public void editComment(String videoId, String commentId, CommentDto commentDto) {
        Video video = getVideoById(videoId);
        User currentUser = userService.getCurrentUser();

        Comment commentToEdit = findComment(video.getComments(), commentId);
        assertCommentAuthor(commentToEdit, currentUser, "edit");

        commentToEdit.setText(commentDto.getCommentText());
        saveComments(video);
    }

    public void addReply(String videoId, String commentId, CommentDto commentDto) {
        Video video = getVideoById(videoId);
        User currentUser = userService.getCurrentUser();

        Comment parentComment = findComment(video.getComments(), commentId);

        Comment reply = new Comment();
        reply.setId(UUID.randomUUID().toString());
        reply.setText(commentDto.getCommentText());
        reply.setAuthorId(currentUser.getId());
        reply.setCreatedAt(LocalDateTime.now());
        reply.setParentCommentId(commentId);

        if (parentComment.getReplies() == null) {
            parentComment.setReplies(new ArrayList<>());
        }
        parentComment.addReply(reply);
        saveComments(video);

        // Tell the person who was replied to, and the video owner (once, if they're a different person)
        notificationService.notifyVideoActivity(parentComment.getAuthorId(), currentUser, "NEW_REPLY",
                "replied to your comment", video.getId(), video.getThumbnailUrl(), reply.getText());
        if (!Objects.equals(video.getUserId(), parentComment.getAuthorId())) {
            notificationService.notifyVideoActivity(video.getUserId(), currentUser, "NEW_COMMENT",
                    "replied to a comment on your video", video.getId(), video.getThumbnailUrl(), reply.getText());
        }
    }

    /** Finds a comment or reply (at any depth) by id. */
    private Comment findComment(List<Comment> comments, String commentId) {
        Comment found = searchComment(comments, commentId);
        if (found == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cannot find comment with id " + commentId);
        }
        return found;
    }

    private Comment searchComment(List<Comment> comments, String commentId) {
        if (comments == null) return null;
        for (Comment comment : comments) {
            if (commentId.equals(comment.getId())) return comment;
            Comment nested = searchComment(comment.getReplies(), commentId);
            if (nested != null) return nested;
        }
        return null;
    }

    private boolean removeComment(List<Comment> comments, String commentId) {
        if (comments == null) return false;
        if (comments.removeIf(comment -> commentId.equals(comment.getId()))) return true;
        for (Comment comment : comments) {
            if (removeComment(comment.getReplies(), commentId)) return true;
        }
        return false;
    }

    private void assertCommentAuthor(Comment comment, User user, String action) {
        if (!Objects.equals(comment.getAuthorId(), user.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You are not authorized to " + action + " this comment");
        }
    }

    /** Writes only the comments array, leaving like/view counters untouched. */
    private void saveComments(Video video) {
        mongoTemplate.updateFirst(byId(video.getId()), new Update().set("comments", video.getComments()), Video.class);
    }

    public List<VideoDto> getUserVideos(String userId) {
        List<Video> videos = videoRepository.findByUserId(userId);
        return videos.stream().map(this::mapToVideoDto).toList();
    }

    public List<VideoDto> getHistory() {
        User currentUser = userService.getCurrentUser();
        Set<String> videoHistory = currentUser.getVideoHistory();
        if (videoHistory == null || videoHistory.isEmpty()) {
            return List.of();
        }
        List<Video> videos = videoRepository.findAllById(videoHistory);
        return videos.stream().map(this::mapToVideoDto).toList();
    }

    public List<VideoDto> getLikedVideos() {
        User currentUser = userService.getCurrentUser();
        Set<String> likedVideos = currentUser.getLikedVideos();
        if (likedVideos == null || likedVideos.isEmpty()) {
            return List.of();
        }
        List<Video> videos = videoRepository.findAllById(likedVideos);
        return videos.stream().map(this::mapToVideoDto).toList();
    }

    public List<VideoDto> getSubscriptionVideos() {
        User currentUser = userService.getCurrentUser();
        Set<String> subscribedToUsers = currentUser.getSubscribedToUsers();
        if (subscribedToUsers == null || subscribedToUsers.isEmpty()) {
            return List.of();
        }
        List<Video> videos = videoRepository.findByUserIdIn(subscribedToUsers);
        videos.sort((v1, v2) -> v2.getCreatedAt().compareTo(v1.getCreatedAt()));
        return videos.stream().map(this::mapToVideoDto).toList();
    }
}
