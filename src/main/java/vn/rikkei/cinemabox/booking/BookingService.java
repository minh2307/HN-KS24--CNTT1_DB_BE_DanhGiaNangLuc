package vn.rikkei.cinemabox.booking;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.cinemabox.common.ResourceNotFoundException;

/**
 * Điều phối đặt/huỷ vé: giữ per-showtime lock bên ngoài ranh giới @Transactional
 * để giao dịch kết thúc hoàn toàn trước khi luồng kế tiếp đọc dữ liệu suất chiếu.
 */
@Service
public class BookingService {

    private final BookingRepository bookingRepository;
    private final ShowtimeLockManager showtimeLockManager;
    private final BookingTransactionService bookingTransactionService;

    public BookingService(
            BookingRepository bookingRepository,
            ShowtimeLockManager showtimeLockManager,
            BookingTransactionService bookingTransactionService) {
        this.bookingRepository = bookingRepository;
        this.showtimeLockManager = showtimeLockManager;
        this.bookingTransactionService = bookingTransactionService;
    }

    @Transactional(readOnly = true)
    public BookingDetailResponse getById(Long id) {
        Booking booking = bookingRepository.findDetailById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy vé id=" + id));
        return BookingDetailResponse.from(booking);
    }

    public BookingResponse create(CreateBookingRequest request) {
        return showtimeLockManager.executeWithLock(
                request.showtimeId(),
                () -> bookingTransactionService.createInTransaction(request));
    }

    public BookingResponse cancel(Long id) {
        Long showtimeId = bookingTransactionService.findShowtimeIdForBooking(id);
        return showtimeLockManager.executeWithLock(
                showtimeId,
                () -> bookingTransactionService.cancelInTransaction(id));
    }
}
