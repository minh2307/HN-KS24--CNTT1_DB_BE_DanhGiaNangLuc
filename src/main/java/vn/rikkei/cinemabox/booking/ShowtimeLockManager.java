package vn.rikkei.cinemabox.booking;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Quản lý khoá theo từng showtimeId với đếm tham chiếu nguyên tử để tuần tự hoá các yêu cầu
 * cùng suất chiếu mà vẫn xử lý song song các suất khác nhau và dọn sạch lock khi hết luồng dùng.
 */
@Component
public class ShowtimeLockManager {

    private static final class LockEntry {
        private final ReentrantLock lock = new ReentrantLock();
        private int activeCount;
    }

    private final ConcurrentHashMap<Long, LockEntry> locks = new ConcurrentHashMap<>();

    public <T> T executeWithLock(Long showtimeId, Supplier<T> action) {
        Objects.requireNonNull(showtimeId, "showtimeId must not be null");
        LockEntry entry = locks.compute(showtimeId, (id, existing) -> {
            LockEntry current = existing != null ? existing : new LockEntry();
            current.activeCount++;
            return current;
        });

        boolean locked = false;
        try {
            entry.lock.lock();
            locked = true;
            return action.get();
        } finally {
            if (locked) {
                entry.lock.unlock();
            }
            // Chỉ xoá entry khỏi map khi không còn luồng nào giữ hoặc chờ trên lock này.
            locks.computeIfPresent(showtimeId, (id, existing) -> {
                existing.activeCount--;
                return existing.activeCount == 0 ? null : existing;
            });
        }
    }

    int activeLockCount() {
        return locks.size();
    }
}
