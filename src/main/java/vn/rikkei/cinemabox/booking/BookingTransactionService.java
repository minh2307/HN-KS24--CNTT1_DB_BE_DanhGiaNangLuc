package vn.rikkei.cinemabox.booking;

import java.time.LocalDateTime;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.cinemabox.common.InvalidStateException;
import vn.rikkei.cinemabox.common.NotEnoughSeatsException;
import vn.rikkei.cinemabox.common.ResourceNotFoundException;
import vn.rikkei.cinemabox.customer.Customer;
import vn.rikkei.cinemabox.customer.CustomerRepository;
import vn.rikkei.cinemabox.payment.PaymentGateway;
import vn.rikkei.cinemabox.showtime.Showtime;
import vn.rikkei.cinemabox.showtime.ShowtimeRepository;

/**
 * Thực thi nghiệp vụ đặt và huỷ vé bên trong ranh giới @Transactional.
 * Được gọi từ BookingService sau khi đã giữ per-showtime lock để transaction luôn commit/rollback
 * hoàn toàn trước khi nhả lock.
 */
@Service
public class BookingTransactionService {

    private static final String STATUS_CONFIRMED = "CONFIRMED";
    private static final String STATUS_CANCELLED = "CANCELLED";
    private static final String MEMBER_GOLD = "GOLD";

    private final BookingRepository bookingRepository;
    private final CustomerRepository customerRepository;
    private final ShowtimeRepository showtimeRepository;
    private final PaymentGateway paymentGateway;

    public BookingTransactionService(
            BookingRepository bookingRepository,
            CustomerRepository customerRepository,
            ShowtimeRepository showtimeRepository,
            PaymentGateway paymentGateway) {
        this.bookingRepository = bookingRepository;
        this.customerRepository = customerRepository;
        this.showtimeRepository = showtimeRepository;
        this.paymentGateway = paymentGateway;
    }

    @Transactional
    public BookingResponse createInTransaction(CreateBookingRequest request) {
        Customer customer = customerRepository.findById(request.customerId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy khách hàng id=" + request.customerId()));
        Showtime showtime = showtimeRepository.findById(request.showtimeId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy suất chiếu id=" + request.showtimeId()));

        int remainingSeats = showtime.getAvailableSeats() - request.quantity();
        if (remainingSeats < 0) {
            throw new NotEnoughSeatsException("Suất chiếu id=" + showtime.getId() + " không còn đủ ghế trống");
        }

        long totalAmount = calculateTotalAmount(showtime.getPrice(), request.quantity(), customer.getMemberLevel());

        // Trừ ghế trong DB trước khi thanh toán để PaymentFailedException kích hoạt rollback giao dịch.
        showtime.setAvailableSeats(remainingSeats);
        showtimeRepository.saveAndFlush(showtime);

        String paymentRef = paymentGateway.charge(customer.getId(), totalAmount);

        Booking booking = new Booking();
        booking.setCustomer(customer);
        booking.setShowtime(showtime);
        booking.setQuantity(request.quantity());
        booking.setTotalAmount(totalAmount);
        booking.setStatus(STATUS_CONFIRMED);
        booking.setPaymentRef(paymentRef);
        booking.setCreatedAt(LocalDateTime.now());

        Booking saved = bookingRepository.saveAndFlush(booking);
        return BookingResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public Long findShowtimeIdForBooking(Long bookingId) {
        return bookingRepository.findShowtimeIdById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy vé id=" + bookingId));
    }

    @Transactional
    public BookingResponse cancelInTransaction(Long bookingId) {
        Booking booking = bookingRepository.findWithCustomerAndShowtimeById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy vé id=" + bookingId));

        if (!STATUS_CONFIRMED.equals(booking.getStatus())) {
            throw new InvalidStateException("Chỉ có thể huỷ vé đang ở trạng thái CONFIRMED");
        }

        booking.setStatus(STATUS_CANCELLED);
        Showtime showtime = booking.getShowtime();
        showtime.setAvailableSeats(showtime.getAvailableSeats() + booking.getQuantity());

        showtimeRepository.saveAndFlush(showtime);
        Booking saved = bookingRepository.saveAndFlush(booking);
        return BookingResponse.from(saved);
    }

    private long calculateTotalAmount(long unitPrice, int quantity, String memberLevel) {
        long subtotal = Math.multiplyExact(unitPrice, (long) quantity);
        if (MEMBER_GOLD.equals(memberLevel)) {
            return (subtotal * 85L) / 100L;
        }
        return subtotal;
    }
}
