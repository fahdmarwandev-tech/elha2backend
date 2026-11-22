package com.game3alhaq.service;

import com.game3alhaq.dto.request.BookingRequests.AdminCreateBookingRequest;
import com.game3alhaq.dto.request.BookingRequests.CreateBookingRequest;
import com.game3alhaq.dto.request.BookingRequests.UpdateBookingStatusRequest;
import com.game3alhaq.dto.response.BookingResponses.BookingInitiationResponse;
import com.game3alhaq.dto.response.BookingResponses.BookingResponse;
import com.game3alhaq.entity.Booking;
import com.game3alhaq.entity.Hall;
import com.game3alhaq.entity.HallBlackout;
import com.game3alhaq.exception.BookingConflictException;
import com.game3alhaq.mapper.BookingMapper;
import com.game3alhaq.repository.BookingRepository;
import com.game3alhaq.repository.HallBlackoutRepository;
import com.game3alhaq.repository.HallRepository;
import com.game3alhaq.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingServiceTest {

    @Mock
    private BookingRepository bookingRepository;
    @Mock
    private HallRepository hallRepository;
    @Mock
    private HallBlackoutRepository blackoutRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private MailService mailService;
    @Mock
    private BookingMapper bookingMapper;

    @InjectMocks
    private BookingService bookingService;

    private Hall hall;
    private CreateBookingRequest createRequest;

    @BeforeEach
    void setUp() {
        hall = Hall.builder()
                .id(1L).name("قاعة المجلس العام").slug("al-majlis")
                .capacity(700).hourlyRate(BigDecimal.valueOf(10.0)).currency("OMR")
                .bufferHours(1).openHour(13).closeHour(24).isActive(true).build();

        createRequest = CreateBookingRequest.builder()
                .hallId(1L).fullName("أحمد البلوشي").nationalId("12345678")
                .phone("96891234567").secondaryPhone("96897654321").email("ahmed@example.com")
                .bookingType("KATB_KETAB").eventDate(LocalDate.now().plusDays(5))
                .startHour(16).endHour(19).notes("مناسبة عائلية")
                .paymentReceiptImageUrl("/uploads/receipts/receipt_test.png")
                .build();
    }

    @Test
    @DisplayName("Successfully initiate booking with PENDING_APPROVAL status and notify staff emails")
    void createBooking_Success() {
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of());
        when(bookingRepository.findConflictingBookingsWithBuffer(anyLong(), any(), anyInt(), anyInt(), anyInt()))
                .thenReturn(List.of());
        when(bookingRepository.findByCode(anyString())).thenReturn(Optional.empty());

        Booking savedBooking = Booking.builder()
                .id(100L).code("DAR-A1B2C3").hall(hall).fullName("أحمد البلوشي")
                .email("ahmed@example.com").phone("96891234567")
                .bookingType("KATB_KETAB").eventDate(createRequest.getEventDate())
                .startHour(16).endHour(19).durationHours(3)
                .totalAmount(BigDecimal.valueOf(30.0))
                .paymentReceiptImageUrl("/uploads/receipts/receipt_test.png")
                .status("PENDING_APPROVAL").orderStatus("PENDING_APPROVAL").build();
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        BookingResponse response = BookingResponse.builder().id(100L).code("DAR-A1B2C3").status("PENDING_APPROVAL").build();
        when(bookingMapper.toResponse(savedBooking)).thenReturn(response);

        BookingInitiationResponse result = bookingService.createBooking(createRequest);

        assertNotNull(result);
        assertEquals("PENDING_APPROVAL", result.getBooking().getStatus());
        verify(mailService, times(1)).sendNewPendingBookingAlertToStaff(any(MailService.BookingMailPayload.class));
    }

    @Test
    @DisplayName("Fail booking creation when payment receipt proof is missing")
    void createBooking_MissingReceipt_ThrowsException() {
        createRequest.setPaymentReceiptImageUrl("   ");

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
        verify(mailService, never()).sendNewPendingBookingAlertToStaff(any());
    }

    @Test
    @DisplayName("Fail booking creation when conflicting with existing reservation turnaround buffer")
    void createBooking_BufferConflict_ThrowsException() {
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of());

        Booking existing = Booking.builder().id(50L).startHour(14).endHour(16).build();
        when(bookingRepository.findConflictingBookingsWithBuffer(anyLong(), any(), anyInt(), anyInt(), anyInt()))
                .thenReturn(List.of(existing));

        assertThrows(BookingConflictException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
        verify(mailService, never()).sendNewPendingBookingAlertToStaff(any());
    }

    @Test
    @DisplayName("Fail booking when date falls on a full-day blackout")
    void createBooking_FullDayBlackout_ThrowsException() {
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        HallBlackout blackout = HallBlackout.builder()
                .id(1L).blackoutDate(createRequest.getEventDate()).reason("صيانة دورية للمكيفات").build();
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of(blackout));

        assertThrows(BookingConflictException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Fail booking when hours are outside hall operating hours")
    void createBooking_OutsideOperatingHours_ThrowsException() {
        createRequest.setStartHour(11);
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
    }

    @Test
    @DisplayName("Fail booking when start hour is greater than or equal to end hour")
    void createBooking_InvalidHourRange_ThrowsException() {
        createRequest.setStartHour(18);
        createRequest.setEndHour(16);
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
    }

    @Test
    @DisplayName("Admin manual booking with skipPayment confirms immediately and sends confirmation email")
    void adminCreateBooking_SkipPayment_ConfirmedImmediately() {
        AdminCreateBookingRequest adminReq = AdminCreateBookingRequest.builder()
                .hallId(1L).fullName("سالم الحارثي").nationalId("87654321")
                .phone("96898765432").email("salem@example.com").bookingType("AZA")
                .eventDate(LocalDate.now().plusDays(2)).startHour(14).endHour(18)
                .skipPayment(true).build();

        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of());
        when(bookingRepository.findConflictingBookingsWithBuffer(anyLong(), any(), anyInt(), anyInt(), anyInt()))
                .thenReturn(List.of());

        Booking confirmedBooking = Booking.builder()
                .id(101L).code("DAR-X9Y8Z7").hall(hall).status("CONFIRMED").build();
        when(bookingRepository.save(any(Booking.class))).thenReturn(confirmedBooking);
        when(bookingMapper.toResponse(confirmedBooking))
                .thenReturn(BookingResponse.builder().id(101L).status("CONFIRMED").build());

        BookingResponse res = bookingService.adminCreateBooking(adminReq);

        assertEquals("CONFIRMED", res.getStatus());
        verify(mailService, times(1)).sendBookingConfirmation(any(MailService.BookingMailPayload.class));
    }

    @Test
    @DisplayName("Admin confirms pending booking and triggers confirmation email")
    void updateBookingStatus_ConfirmPending_SendsConfirmationEmail() {
        Booking booking = Booking.builder()
                .id(10L).code("DAR-CONF01").hall(hall).email("ahmed@example.com")
                .status("PENDING_APPROVAL").build();
        when(bookingRepository.findByIdWithDetails(10L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(booking)).thenReturn(booking);
        when(bookingMapper.toResponse(booking))
                .thenReturn(BookingResponse.builder().id(10L).status("CONFIRMED").build());

        UpdateBookingStatusRequest req = UpdateBookingStatusRequest.builder().status("CONFIRMED").build();
        BookingResponse res = bookingService.updateBookingStatus(10L, req);

        assertEquals("CONFIRMED", res.getStatus());
        verify(mailService, times(1)).sendBookingConfirmation(any(MailService.BookingMailPayload.class));
        verify(mailService, never()).sendBookingRejection(any(), any());
    }

    @Test
    @DisplayName("Admin rejects pending booking and triggers rejection email to customer")
    void updateBookingStatus_RejectPending_SendsRejectionEmail() {
        Booking booking = Booking.builder()
                .id(11L).code("DAR-REJ01").hall(hall).email("ahmed@example.com")
                .status("PENDING_APPROVAL").build();
        when(bookingRepository.findByIdWithDetails(11L)).thenReturn(Optional.of(booking));
        when(bookingRepository.save(booking)).thenReturn(booking);
        when(bookingMapper.toResponse(booking))
                .thenReturn(BookingResponse.builder().id(11L).status("REJECTED").build());

        UpdateBookingStatusRequest req = UpdateBookingStatusRequest.builder()
                .status("REJECTED")
                .rejectionReason("صورة الإيصال غير واضحة")
                .build();
        BookingResponse res = bookingService.updateBookingStatus(11L, req);

        assertEquals("REJECTED", res.getStatus());
        verify(mailService, times(1)).sendBookingRejection(any(MailService.BookingMailPayload.class), eq("صورة الإيصال غير واضحة"));
        verify(mailService, never()).sendBookingConfirmation(any(MailService.BookingMailPayload.class));
    }

    @Test
    @DisplayName("Re-confirming a rejected booking fails when another booking has taken the slot")
    void updateBookingStatus_ReconfirmRejectedWithConflict_ThrowsConflict() {
        LocalDate futureDate = LocalDate.now().plusDays(7);
        Booking rejectedBooking = Booking.builder()
                .id(12L).code("DAR-REJ02").hall(hall).bookingType("katbketab")
                .eventDate(futureDate).endDate(futureDate).startHour(16).endHour(18)
                .status("REJECTED").build();
        Booking conflictingBooking = Booking.builder().id(99L).startHour(16).endHour(18).build();

        when(bookingRepository.findByIdWithDetails(12L)).thenReturn(Optional.of(rejectedBooking));
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), eq(futureDate))).thenReturn(List.of());
        when(bookingRepository.findConflictingBookingsWithBufferExcluding(1L, 12L, futureDate, 16, 18, 1))
                .thenReturn(List.of(conflictingBooking));

        UpdateBookingStatusRequest req = UpdateBookingStatusRequest.builder().status("CONFIRMED").build();
        assertThrows(BookingConflictException.class, () -> bookingService.updateBookingStatus(12L, req));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Admin updating booking status with invalid value throws exception")
    void updateBookingStatus_InvalidStatus_ThrowsException() {
        Booking booking = Booking.builder().id(10L).status("PENDING_APPROVAL").build();
        when(bookingRepository.findByIdWithDetails(10L)).thenReturn(Optional.of(booking));

        UpdateBookingStatusRequest req = UpdateBookingStatusRequest.builder().status("UNKNOWN_STATUS").build();
        assertThrows(IllegalArgumentException.class, () -> bookingService.updateBookingStatus(10L, req));
    }

    @Test
    @DisplayName("Fail 3aza booking when startHour is before Dhuhr (12:00)")
    void createBooking_AzaBeforeDhuhr_ThrowsException() {
        hall.setOpenHour(0);
        hall.setCloseHour(24);
        createRequest.setBookingType("3aza");
        createRequest.setStartHour(9);
        createRequest.setEndHour(15);
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Fail 3aza booking when endHour exceeds Maghrib time (18:00)")
    void createBooking_AzaAfterMaghrib_ThrowsException() {
        hall.setOpenHour(0);
        hall.setCloseHour(24);
        createRequest.setBookingType("3aza");
        createRequest.setStartHour(17);
        createRequest.setEndHour(19);
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("3aza booking from Dhuhr to Maghrib spans 3 consecutive days and validates all 3 days")
    void createBooking_AzaSpansThreeDays_Success() {
        hall.setOpenHour(0);
        hall.setCloseHour(24);
        LocalDate start = LocalDate.now().plusDays(10);
        createRequest.setBookingType("3aza");
        createRequest.setEventDate(start);
        createRequest.setStartHour(12);
        createRequest.setEndHour(18);

        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of());
        when(bookingRepository.findConflictingBookingsWithBuffer(anyLong(), any(), anyInt(), anyInt(), anyInt()))
                .thenReturn(List.of());
        when(bookingRepository.findByCode(anyString())).thenReturn(Optional.empty());
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        when(bookingMapper.toResponse(any(Booking.class))).thenAnswer(inv -> {
            Booking b = inv.getArgument(0);
            return BookingResponse.builder()
                    .eventDate(b.getEventDate())
                    .endDate(b.getEndDate())
                    .daysCount(b.getDaysCount())
                    .totalAmount(b.getTotalAmount())
                    .build();
        });

        BookingInitiationResponse res = bookingService.createBooking(createRequest);

        assertEquals(start, res.getBooking().getEventDate());
        assertEquals(start.plusDays(2), res.getBooking().getEndDate());
        assertEquals(3, res.getBooking().getDaysCount());
        assertEquals(List.of(start, start.plusDays(1), start.plusDays(2)), res.getBooking().getReservedDates());
        assertEquals("عزاء (3 أيام)", res.getBooking().getEventLabel());
        assertEquals("من 12:00 ظهراً (الظهر) إلى 06:00 مساءً (المغرب)", res.getBooking().getFormattedTimeRange());
        assertEquals(0, BigDecimal.valueOf(180.0).compareTo(res.getBooking().getTotalAmount()));
        verify(bookingRepository, times(3)).findConflictingBookingsWithBuffer(
                eq(1L), any(LocalDate.class), eq(12), eq(18), eq(1));
    }

    @Test
    @DisplayName("Fail 3aza booking when hall is reserved for katbketab between Dhuhr and Maghrib on any of the 3 days")
    void createBooking_AzaConflictsWithKatbKetabOnSharedHall_ThrowsException() {
        hall.setOpenHour(0);
        hall.setCloseHour(24);
        LocalDate day1 = LocalDate.now().plusDays(10);
        LocalDate day2 = day1.plusDays(1);
        createRequest.setBookingType("3aza");
        createRequest.setEventDate(day1);
        createRequest.setStartHour(12);
        createRequest.setEndHour(18);

        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));
        when(blackoutRepository.findAllByHallIdAndBlackoutDate(eq(1L), any(LocalDate.class)))
                .thenReturn(List.of());
        when(bookingRepository.findConflictingBookingsWithBuffer(eq(1L), eq(day1), eq(12), eq(18), eq(1)))
                .thenReturn(List.of());

        Booking existingKatbKetab = Booking.builder()
                .id(77L).bookingType("katbketab").eventDate(day2).startHour(14).endHour(16).build();
        when(bookingRepository.findConflictingBookingsWithBuffer(eq(1L), eq(day2), eq(12), eq(18), eq(1)))
                .thenReturn(List.of(existingKatbKetab));

        assertThrows(BookingConflictException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
    }

    @Test
    @DisplayName("Fail booking when eventDate is in the past")
    void createBooking_PastDate_ThrowsException() {
        createRequest.setEventDate(LocalDate.now().minusDays(1));
        when(hallRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(hall));

        assertThrows(IllegalArgumentException.class, () -> bookingService.createBooking(createRequest));
        verify(bookingRepository, never()).save(any());
    }
}
