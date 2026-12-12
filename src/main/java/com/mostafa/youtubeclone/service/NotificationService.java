package com.mostafa.youtubeclone.service;

import com.mostafa.youtubeclone.dto.NotificationDto;
import com.mostafa.youtubeclone.model.Notification;
import com.mostafa.youtubeclone.model.User;
import com.mostafa.youtubeclone.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationRepository notificationRepository;
    private final UserService userService;

    public void createNotification(String userId, String message, String videoId, String videoThumbnail, String type) {
        Notification notification = new Notification();
        notification.setUserId(userId);
        notification.setMessage(message);
        notification.setVideoId(videoId);
        notification.setVideoThumbnail(videoThumbnail);
        notification.setType(type);
        notification.setRead(false);
        notification.setCreatedAt(LocalDateTime.now());
        notificationRepository.save(notification);
    }

    public void notifySubscribers(String uploaderUserId, String videoId, String videoTitle, String videoThumbnail) {
        User uploader = userService.getUserById(uploaderUserId);
        Set<String> subscribers = uploader.getSubscribers();
        if (subscribers != null) {
            String message = uploader.getFullName() + " uploaded a new video: " + videoTitle;
            for (String subscriberId : subscribers) {
                createNotification(subscriberId, message, videoId, videoThumbnail, "NEW_VIDEO");
            }
        }
    }

    /** Tells a channel owner that someone subscribed to them. */
    public void notifyNewSubscriber(String channelOwnerId, User subscriber) {
        Notification notification = new Notification();
        notification.setUserId(channelOwnerId);
        notification.setMessage(subscriber.getFullName() + " subscribed to your channel");
        notification.setType("NEW_SUBSCRIBER");
        notification.setActorId(subscriber.getId());
        notification.setActorPicture(subscriber.getPicture());
        notification.setRead(false);
        notification.setCreatedAt(LocalDateTime.now());
        notificationRepository.save(notification);
    }

    /**
     * Notifies recipientId that actor did something on a video (comment/reply).
     * Does nothing when the recipient is the actor, so you aren't notified about your own activity.
     */
    public void notifyVideoActivity(String recipientId, User actor, String type, String action,
                                    String videoId, String videoThumbnail, String text) {
        if (recipientId == null || recipientId.equals(actor.getId())) {
            return;
        }
        Notification notification = new Notification();
        notification.setUserId(recipientId);
        notification.setMessage(actor.getFullName() + " " + action + ": \"" + snippet(text) + "\"");
        notification.setVideoId(videoId);
        notification.setVideoThumbnail(videoThumbnail);
        notification.setType(type);
        notification.setActorId(actor.getId());
        notification.setActorPicture(actor.getPicture());
        notification.setRead(false);
        notification.setCreatedAt(LocalDateTime.now());
        notificationRepository.save(notification);
    }

    private static String snippet(String text) {
        if (text == null) return "";
        String trimmed = text.strip();
        return trimmed.length() > 80 ? trimmed.substring(0, 77) + "..." : trimmed;
    }

    public List<NotificationDto> getUserNotifications(String userId) {
        List<Notification> notifications = notificationRepository.findByUserIdOrderByCreatedAtDesc(userId);
        return notifications.stream().map(this::mapToNotificationDto).toList();
    }

    public void markAsRead(String notificationId) {
        Notification notification = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new IllegalArgumentException("Cannot find notification with id " + notificationId));
        notification.setRead(true);
        notificationRepository.save(notification);
    }

    public void markAllAsRead(String userId) {
        List<Notification> notifications = notificationRepository.findByUserIdOrderByCreatedAtDesc(userId);
        notifications.forEach(notification -> notification.setRead(true));
        notificationRepository.saveAll(notifications);
    }

    public long getUnreadCount(String userId) {
        return notificationRepository.countByUserIdAndReadFalse(userId);
    }

    private NotificationDto mapToNotificationDto(Notification notification) {
        return NotificationDto.builder()
                .id(notification.getId())
                .message(notification.getMessage())
                .videoId(notification.getVideoId())
                .videoThumbnail(notification.getVideoThumbnail())
                .type(notification.getType())
                .actorId(notification.getActorId())
                .actorPicture(notification.getActorPicture())
                .read(notification.isRead())
                .createdAt(notification.getCreatedAt())
                .build();
    }
}
