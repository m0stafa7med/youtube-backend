package com.mostafa.youtubeclone.service;

import com.mostafa.youtubeclone.dto.CommentDto;
import com.mostafa.youtubeclone.model.Comment;
import com.mostafa.youtubeclone.model.Notification;
import com.mostafa.youtubeclone.model.User;
import com.mostafa.youtubeclone.model.Video;
import com.mostafa.youtubeclone.repository.NotificationRepository;
import com.mostafa.youtubeclone.repository.VideoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Comments and replies notify the right people, and never the person who wrote them. */
class CommentNotificationTest {

    private final User owner = User.builder().id("owner").fullName("Owner").build();
    private final User alice = User.builder().id("alice").fullName("Alice").picture("http://alice").build();
    private final User bob = User.builder().id("bob").fullName("Bob").build();

    private UserService userService;
    private NotificationRepository notificationRepository;
    private VideoService videoService;
    private Video video;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        notificationRepository = mock(NotificationRepository.class);
        VideoRepository videoRepository = mock(VideoRepository.class);
        NotificationService notificationService = new NotificationService(notificationRepository, userService);
        videoService = new VideoService(mock(FileStorageService.class), videoRepository, userService,
                notificationService, mock(MongoTemplate.class));

        video = new Video();
        video.setId("v1");
        video.setUserId(owner.getId());
        video.setThumbnailUrl("http://thumb");
        video.setComments(new ArrayList<>());
        when(videoRepository.findById("v1")).thenReturn(Optional.of(video));
    }

    private void loginAs(User user) {
        when(userService.getCurrentUser()).thenReturn(user);
    }

    private static CommentDto text(String t) {
        CommentDto dto = new CommentDto();
        dto.setCommentText(t);
        return dto;
    }

    private List<Notification> saved() {
        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(notificationRepository, atLeast(0)).save(captor.capture());
        return captor.getAllValues();
    }

    private Comment commentBy(User author) {
        Comment comment = new Comment();
        comment.setId("c-" + author.getId());
        comment.setAuthorId(author.getId());
        comment.setText("hello");
        video.getComments().add(comment);
        return comment;
    }

    @Test
    void commentNotifiesVideoOwner() {
        loginAs(alice);
        videoService.addComment("v1", text("nice video"));

        List<Notification> notifications = saved();
        assertEquals(1, notifications.size());
        Notification n = notifications.get(0);
        assertEquals("owner", n.getUserId());
        assertEquals("NEW_COMMENT", n.getType());
        assertEquals("Alice commented on your video: \"nice video\"", n.getMessage());
        assertEquals("v1", n.getVideoId());
        assertEquals("http://thumb", n.getVideoThumbnail());
        assertEquals("alice", n.getActorId());
        assertEquals("http://alice", n.getActorPicture());
        assertFalse(n.isRead());
    }

    @Test
    void ownCommentDoesNotNotify() {
        loginAs(owner);
        videoService.addComment("v1", text("my own comment"));
        verify(notificationRepository, never()).save(any());
    }

    @Test
    void replyNotifiesCommentAuthorAndVideoOwner() {
        Comment aliceComment = commentBy(alice);
        loginAs(bob);
        videoService.addReply("v1", aliceComment.getId(), text("agreed"));

        List<Notification> notifications = saved();
        assertEquals(2, notifications.size());
        assertEquals("alice", notifications.get(0).getUserId());
        assertEquals("NEW_REPLY", notifications.get(0).getType());
        assertEquals("Bob replied to your comment: \"agreed\"", notifications.get(0).getMessage());
        assertEquals("owner", notifications.get(1).getUserId());
        assertEquals("Bob replied to a comment on your video: \"agreed\"", notifications.get(1).getMessage());
    }

    @Test
    void ownerReplyingNotifiesOnlyTheCommentAuthor() {
        Comment aliceComment = commentBy(alice);
        loginAs(owner);
        videoService.addReply("v1", aliceComment.getId(), text("thanks"));

        List<Notification> notifications = saved();
        assertEquals(1, notifications.size());
        assertEquals("alice", notifications.get(0).getUserId());
    }

    @Test
    void replyToOwnersCommentNotifiesOwnerOnce() {
        Comment ownerComment = commentBy(owner);
        loginAs(alice);
        videoService.addReply("v1", ownerComment.getId(), text("hi"));

        List<Notification> notifications = saved();
        assertEquals(1, notifications.size());
        assertEquals("owner", notifications.get(0).getUserId());
        assertEquals("NEW_REPLY", notifications.get(0).getType());
    }

    @Test
    void longCommentsAreShortenedInTheMessage() {
        loginAs(alice);
        videoService.addComment("v1", text("x".repeat(200)));
        String message = saved().get(0).getMessage();
        assertTrue(message.endsWith("...\""), message);
        assertTrue(message.length() < 120, message);
    }
}
