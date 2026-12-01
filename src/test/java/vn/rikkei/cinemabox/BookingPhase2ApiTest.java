package vn.rikkei.cinemabox;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import vn.rikkei.cinemabox.booking.BookingRepository;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class BookingPhase2ApiTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void createBookingStandardCustomerReturns201AndDeductsSeats() throws Exception {
        String body = """
                {
                  "customerId": 2,
                  "showtimeId": 9,
                  "quantity": 2
                }
                """;

        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(16))
                .andExpect(jsonPath("$.customerId").value(2))
                .andExpect(jsonPath("$.showtimeId").value(9))
                .andExpect(jsonPath("$.quantity").value(2))
                .andExpect(jsonPath("$.totalAmount").value(160000))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.paymentRef").value(matchesPattern("PAY-[A-F0-9]{8}")))
                .andExpect(jsonPath("$.createdAt").value(matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")));

        Integer availableSeats = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 9", Integer.class);
        assertEquals(98, availableSeats);
        assertEquals(16L, bookingRepository.count());

        mvc.perform(get("/api/bookings/16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.totalAmount").value(160000));
    }

    @Test
    void createBookingGoldCustomerGets15PercentDiscountRoundedDown() throws Exception {
        // Thêm suất chiếu có giá lẻ để kiểm chứng làm tròn xuống tới đồng: 10003 * 1 * 85 / 100 = 8502.
        jdbcTemplate.update(
                "INSERT INTO showtimes (movie_id, room_id, start_time, price, available_seats) "
                        + "VALUES (1, 1, '2026-12-10 18:00:00', 10003, 10)");
        Long oddShowtimeId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM showtimes", Long.class);

        String body = """
                {
                  "customerId": 1,
                  "showtimeId": %d,
                  "quantity": 1
                }
                """.formatted(oddShowtimeId);

        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalAmount").value(8502))
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
    }

    @Test
    void createBookingExactRemainingSeatsSucceedsAndNextBookingReturns409() throws Exception {
        // Suất 7 có 8 ghế trống, giá 90.000 -> đặt đúng 8 ghế (720.000) thành công, còn 0 ghế.
        String buyAll = """
                {
                  "customerId": 2,
                  "showtimeId": 7,
                  "quantity": 8
                }
                """;
        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buyAll))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalAmount").value(720000));

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 7", Integer.class);
        assertEquals(0, remaining);

        String buyOneMore = """
                {
                  "customerId": 2,
                  "showtimeId": 7,
                  "quantity": 1
                }
                """;
        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buyOneMore))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("NOT_ENOUGH_SEATS"));

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 7", Integer.class));
    }

    @Test
    void createBookingValidationFailedReturns400WithDetails() throws Exception {
        long countBefore = bookingRepository.count();

        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details", hasSize(3)))
                .andExpect(jsonPath("$.details[*].field",
                        containsInAnyOrder("customerId", "showtimeId", "quantity")));

        String outOfRangeQty = """
                {
                  "customerId": 2,
                  "showtimeId": 9,
                  "quantity": 9
                }
                """;
        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(outOfRangeQty))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details[0].field").value("quantity"));

        assertEquals(countBefore, bookingRepository.count());
    }

    @Test
    void createBookingCustomerOrShowtimeNotFoundReturns404() throws Exception {
        String missingCustomer = """
                {
                  "customerId": 9999,
                  "showtimeId": 9,
                  "quantity": 1
                }
                """;
        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(missingCustomer))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        String missingShowtime = """
                {
                  "customerId": 2,
                  "showtimeId": 9999,
                  "quantity": 1
                }
                """;
        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(missingShowtime))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    void createBookingPaymentFailedReturns402AndRollsBackData() throws Exception {
        // Suất 14 giá 250.000, có 40 ghế; đặt 5 vé -> 1.250.000 > hạn mức 1.000.000 của FakePaymentGateway.
        Integer seatsBefore = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 14", Integer.class);
        long bookingsBefore = bookingRepository.count();

        String body = """
                {
                  "customerId": 2,
                  "showtimeId": 14,
                  "quantity": 5
                }
                """;

        mvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.status").value(402))
                .andExpect(jsonPath("$.error").value("PAYMENT_FAILED"));

        Integer seatsAfter = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 14", Integer.class);
        assertEquals(seatsBefore, seatsAfter);
        assertEquals(bookingsBefore, bookingRepository.count());
    }

    @Test
    void cancelBookingRestoresSeatsAndRejectsInvalidStates() throws Exception {
        // Vé id=1 trong data.sql đang CONFIRMED, showtimeId=1 (35 ghế), quantity=2.
        mvc.perform(post("/api/bookings/1/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.customerId").value(1))
                .andExpect(jsonPath("$.showtimeId").value(1))
                .andExpect(jsonPath("$.quantity").value(2))
                .andExpect(jsonPath("$.totalAmount").value(216000))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.paymentRef").value("PAY-SEED-1"))
                .andExpect(jsonPath("$.createdAt").exists());

        assertEquals(37, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 1", Integer.class));
        assertEquals("CANCELLED", jdbcTemplate.queryForObject(
                "SELECT status FROM bookings WHERE id = 1", String.class));

        // Huỷ lại lần 2 phải trả 409 INVALID_STATE và không cộng trùng ghế.
        mvc.perform(post("/api/bookings/1/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("INVALID_STATE"));

        assertEquals(37, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 1", Integer.class));

        mvc.perform(post("/api/bookings/9999/cancel"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    void databaseCheckConstraintRejectsNegativeAvailableSeats() {
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("UPDATE showtimes SET available_seats = -1 WHERE id = 1"));
        assertEquals(35, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 1", Integer.class));
    }
}
