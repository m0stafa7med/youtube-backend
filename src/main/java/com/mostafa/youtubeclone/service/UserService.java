package com.mostafa.youtubeclone.service;

import com.mostafa.youtubeclone.dto.UserDto;
import com.mostafa.youtubeclone.model.User;
import com.mostafa.youtubeclone.repository.UserRepository;
import com.mostafa.youtubeclone.repository.VideoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository userRepository;
    private final VideoRepository videoRepository;
    private final UserRegistrationService userRegistrationService;
    private final MongoTemplate mongoTemplate;

    public User getCurrentUser() {
        Jwt jwt = (Jwt) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        String sub = jwt.getClaim("sub");

        return userRepository.findBySub(sub)
                .orElseGet(() -> {
                    // Auto-register the user if they have a valid JWT but aren't in the database
                    userRegistrationService.registerUser(jwt.getTokenValue());
                    return userRepository.findBySub(sub)
                            .orElseThrow(() -> new IllegalArgumentException("Cannot find user with sub - " + sub));
                });
    }

    public Optional<User> findCurrentUser() {
        Jwt jwt = (Jwt) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        String sub = jwt.getClaim("sub");
        Optional<User> user = userRepository.findBySub(sub);
        if (user.isEmpty()) {
            // Auto-register
            userRegistrationService.registerUser(jwt.getTokenValue());
            user = userRepository.findBySub(sub);
        }
        return user;
    }

    /**
     * Atomically adds value to the user's set field if it is not there yet.
     * Returns true only if this call added it, so callers can safely adjust counters.
     */
    public boolean addToSetIfAbsent(String userId, String field, String value) {
        Query query = Query.query(Criteria.where("id").is(userId).and(field).ne(value));
        return mongoTemplate.updateFirst(query, new Update().addToSet(field, value), User.class)
                .getModifiedCount() > 0;
    }

    /**
     * Atomically removes value from the user's set field.
     * Returns true only if this call removed it.
     */
    public boolean pullIfPresent(String userId, String field, String value) {
        Query query = Query.query(Criteria.where("id").is(userId).and(field).is(value));
        return mongoTemplate.updateFirst(query, new Update().pull(field, value), User.class)
                .getModifiedCount() > 0;
    }

    public void addVideoToHistory(String videoId) {
        addToSetIfAbsent(getCurrentUser().getId(), "videoHistory", videoId);
    }

    public boolean isSubscribed(String userId) {
        Optional<User> currentUser = findCurrentUser();
        if (currentUser.isEmpty()) return false;
        Set<String> subscribedTo = currentUser.get().getSubscribedToUsers();
        return subscribedTo != null && subscribedTo.contains(userId);
    }

    /** Returns true only when this call created a new subscription (not when already subscribed). */
    public boolean subscribeUser(String userId) {
        User currentUser = getCurrentUser();
        User user = getUserById(userId);
        if (currentUser.getId().equals(user.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "You cannot subscribe to your own channel");
        }

        boolean newlySubscribed = addToSetIfAbsent(currentUser.getId(), "subscribedToUsers", user.getId());
        addToSetIfAbsent(user.getId(), "subscribers", currentUser.getId());
        return newlySubscribed;
    }

    public void unSubscribeUser(String userId) {
        User currentUser = getCurrentUser();
        User user = getUserById(userId);

        pullIfPresent(currentUser.getId(), "subscribedToUsers", user.getId());
        pullIfPresent(user.getId(), "subscribers", currentUser.getId());
    }

    public Set<String> userHistory(String userId) {
        User currentUser = getCurrentUser();
        if (!currentUser.getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You can only view your own watch history");
        }
        return currentUser.getVideoHistory();
    }

    public User getUserById(String userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Cannot find user with userId " + userId));
    }

    public UserDto getUserProfile(String userId) {
        User user = getUserById(userId);
        int videoCount = videoRepository.findByUserId(userId).size();
        return UserDto.builder()
                .id(user.getId())
                .fullName(user.getFullName())
                .picture(user.getPicture())
                .subscriberCount(user.getSubscribers() != null ? user.getSubscribers().size() : 0)
                .videoCount(videoCount)
                .build();
    }
}