package com.game3alhaq.service;

import com.game3alhaq.dto.request.BookingRequests.AdminCreateBookingRequest;
import com.game3alhaq.dto.request.BookingRequests.CreateBookingRequest;
import com.game3alhaq.dto.request.BookingRequests.UpdateBookingStatusRequest;
import com.game3alhaq.dto.response.BookingResponses.BookingInitiationResponse;
import com.game3alhaq.dto.response.BookingResponses.BookingResponse;
import com.game3alhaq.entity.*;
import com.game3alhaq.exception.BookingConflictException;
import com.game3alhaq.exception.ResourceNotFoundException;
import com.game3alhaq.mapper.BookingMapper;
import com.game3alhaq.repository.BookingRepository;
import com.game3alhaq.repository.HallBlackoutRepository;
import com.game3alhaq.repository.HallRepository;
import com.game3alhaq.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

    public static final int DHUHR_START_HOUR = 12;
    public static final int MAGHRIB_CUTOFF_HOUR = 18;
    public static final int AZA_DAYS_COUNT = 3;

    private static final Set<String> ALLOWED_RECEIPT_MIME_TYPES = Set.of(
            "image/jpeg", "image/jpg", "image/png", "image/webp"
    );

    private static final Set<String> LOCKING_STATUSES = Set.of(
            "PENDING_APPROVAL", "CONFIRMED", "APPROVED", "COMPLETED"
    );

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            "PENDING_APPROVAL", "CONFIRMED", "REJECTED", "COMPLETED", "CANCELLED"
    );

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    private final BookingRepository bookingRepository;
    private final HallRepository hallRepository;
    private final HallBlackoutRepository blackoutRepository;
    private final UserRepository userRepository;
    private final MailService mailService;
    private final BookingMapper bookingMapper;

    @Transactional
    public BookingInitiationResponse createBooking(CreateBookingRequest req) {
        if (req.getPaymentReceiptImageUrl() == null || req.getPaymentReceiptImageUrl().isBlank()) {
            throw new IllegalArgumentException("يرجى إرفاق صورة إيصال التحويل البنكي لإرسال طلب الحجز");
        }

        Hall hall = getActiveHallForUpdate(req.getHallId());
        validateTiming(hall, req.getBookingType(), req.getStartHour(), req.getEndHour());
        int effectiveStartHour = isAzaBooking(req.getBookingType()) ? DHUHR_START_HOUR : req.getStartHour();
        int effectiveEndHour = isAzaBooking(req.getBookingType()) ? MAGHRIB_CUTOFF_HOUR : req.getEndHour();
        req.setStartHour(effectiveStartHour);
        req.setEndHour(effectiveEndHour);
        int daysCount = resolveDaysCount(req.getBookingType());
        LocalDate endDate = req.getEventDate().plusDays(daysCount - 1L);
        validateDateRangeAvailability(hall, req.getEventDate(), endDate, effectiveStartHour, effectiveEndHour, null);

        User user = resolveCurrentUser();
        Booking booking = initBookingFromRequest(hall, user, req, daysCount, endDate);
        booking.setPaymentReceiptImageUrl(req.getPaymentReceiptImageUrl().trim());
        booking.setStatus("PENDING_APPROVAL");
        booking.setOrderStatus("PENDING_APPROVAL");
        booking.setPaymentExpiresAt(null);

        Booking saved = bookingRepository.save(booking);

        MailService.BookingMailPayload mailPayload = MailService.BookingMailPayload.from(saved, hall.getName());
        runAfterCommit(() -> mailService.sendNewPendingBookingAlertToStaff(mailPayload));

        return new BookingInitiationResponse(
                enrichBookingResponse(saved, bookingMapper.toResponse(saved))
        );
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public BookingResponse adminCreateBooking(AdminCreateBookingRequest req) {
        Hall hall = getActiveHallForUpdate(req.getHallId());
        validateTiming(hall, req.getBookingType(), req.getStartHour(), req.getEndHour());
        int effectiveStartHour = isAzaBooking(req.getBookingType()) ? DHUHR_START_HOUR : req.getStartHour();
        int effectiveEndHour = isAzaBooking(req.getBookingType()) ? MAGHRIB_CUTOFF_HOUR : req.getEndHour();
        req.setStartHour(effectiveStartHour);
        req.setEndHour(effectiveEndHour);
        int daysCount = resolveDaysCount(req.getBookingType());
        LocalDate endDate = req.getEventDate().plusDays(daysCount - 1L);
        validateDateRangeAvailability(hall, req.getEventDate(), endDate, effectiveStartHour, effectiveEndHour, null);
        Booking booking = initBookingFromAdmin(hall, req, daysCount, endDate);

        boolean confirmDirectly = !Boolean.FALSE.equals(req.getSkipPayment());
        String initialStatus = confirmDirectly ? "CONFIRMED" : "PENDING_APPROVAL";
        if (req.getPaymentReceiptImageUrl() != null && !req.getPaymentReceiptImageUrl().isBlank()) {
            booking.setPaymentReceiptImageUrl(req.getPaymentReceiptImageUrl().trim());
        }
        booking.setStatus(initialStatus);
        booking.setOrderStatus(initialStatus);
        booking.setPaymentExpiresAt(null);

        Booking saved = bookingRepository.save(booking);
        MailService.BookingMailPayload mailPayload = MailService.BookingMailPayload.from(saved, hall.getName());
        if ("CONFIRMED".equals(saved.getStatus())) {
            runAfterCommit(() -> mailService.sendBookingConfirmation(mailPayload));
        } else {
            runAfterCommit(() -> mailService.sendNewPendingBookingAlertToStaff(mailPayload));
        }
        return enrichBookingResponse(saved, bookingMapper.toResponse(saved));
    }

    @Transactional(readOnly = true)
    public BookingResponse getBookingByCode(String code) {
        Booking booking = bookingRepository.findByCodeWithDetails(code)
                .or(() -> bookingRepository.findByCode(code))
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "code", code));
        return enrichBookingResponse(booking, bookingMapper.toResponse(booking));
    }

    @Transactional(readOnly = true)
    public BookingResponse getBookingById(Long id) {
        Booking booking = bookingRepository.findByIdWithDetails(id)
                .or(() -> bookingRepository.findById(id))
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "id", id));
        return enrichBookingResponse(booking, bookingMapper.toResponse(booking));
    }

    @Transactional(readOnly = true)
    public List<BookingResponse> getUserBookings(String userPhoneOrEmail) {
        User user = userRepository.findByPhone(userPhoneOrEmail)
                .or(() -> userRepository.findByEmail(userPhoneOrEmail)).orElse(null);
        Long userId = user != null ? user.getId() : null;
        List<Booking> bookings = bookingRepository.findUserBookings(userId, userPhoneOrEmail);
        return enrichBookingResponseList(bookings, bookingMapper.toResponseList(bookings));
    }

    @Transactional(readOnly = true)
    @PreAuthorize("hasRole('ADMIN')")
    public List<BookingResponse> getAllBookingsAdmin(
            String status, String bookingType, LocalDate fromDate, LocalDate toDate) {
        List<Booking> bookings = bookingRepository.findAdminBookings(status, bookingType, fromDate, toDate);
        return enrichBookingResponseList(bookings, bookingMapper.toResponseList(bookings));
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public BookingResponse updateBookingStatus(Long id, UpdateBookingStatusRequest req) {
        if (req == null || req.getStatus() == null || req.getStatus().isBlank()) {
            throw new IllegalArgumentException("Status is required");
        }
        Booking booking = bookingRepository.findByIdWithDetails(id)
                .or(() -> bookingRepository.findById(id))
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "id", id));

        String previousStatus = booking.getStatus() != null ? booking.getStatus().toUpperCase() : "";
        String newStatus = normalizeStatus(req.getStatus());
        validateStatusTransition(newStatus);

        // If moving from an unlocked status (REJECTED/CANCELLED/EXPIRED) back into a locking status,
        // lock the hall row and verify the slot has not been reserved by another booking in the meantime.
        boolean wasLocked = LOCKING_STATUSES.contains(previousStatus);
        boolean willLock = LOCKING_STATUSES.contains(newStatus);
        if (!wasLocked && willLock && booking.getHall() != null && booking.getEventDate() != null) {
            Hall hall = getActiveHallForUpdate(booking.getHall().getId());
            LocalDate start = booking.getEventDate();
            LocalDate end = booking.getEndDate() != null && !booking.getEndDate().isBefore(start)
                    ? booking.getEndDate()
                    : (isAzaBooking(booking.getBookingType()) ? start.plusDays(AZA_DAYS_COUNT - 1L) : start);
            validateDateRangeAvailabilityExcludingPastCheck(
                    hall, start, end, booking.getStartHour(), booking.getEndHour(), booking.getId());
        }

        booking.setStatus(newStatus);
        booking.setOrderStatus(newStatus);
        Booking saved = bookingRepository.save(booking);

        String hallName = saved.getHall() != null ? saved.getHall().getName() : "قاعة المجلس العام";
        MailService.BookingMailPayload mailPayload = MailService.BookingMailPayload.from(saved, hallName);

        if ("CONFIRMED".equals(newStatus) && !"CONFIRMED".equals(previousStatus)) {
            runAfterCommit(() -> mailService.sendBookingConfirmation(mailPayload));
        } else if ("REJECTED".equals(newStatus) && !"REJECTED".equals(previousStatus)) {
            String reason = req.getRejectionReason();
            runAfterCommit(() -> mailService.sendBookingRejection(mailPayload, reason));
        }

        return enrichBookingResponse(saved, bookingMapper.toResponse(saved));
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public BookingResponse uploadPaymentReceipt(Long bookingId, MultipartFile file) throws IOException {
        Booking booking = bookingRepository.findByIdWithDetails(bookingId)
                .or(() -> bookingRepository.findById(bookingId))
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "id", bookingId));
        return processReceiptUpload(booking, file);
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public BookingResponse uploadPaymentReceiptByCode(String code, MultipartFile file) throws IOException {
        Booking booking = bookingRepository.findByCodeWithDetails(code)
                .or(() -> bookingRepository.findByCode(code))
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "code", code));
        return processReceiptUpload(booking, file);
    }

    public String saveReceiptFile(MultipartFile file) throws IOException {
        String safeMimeType = validateReceiptFile(file);
        String ext = extensionForMimeType(safeMimeType);
        try {
            Path receiptsDir = Paths.get(uploadDir, "receipts").toAbsolutePath().normalize();
            Files.createDirectories(receiptsDir);
            String filename = "receipt_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 8) + ext;
            Path targetPath = receiptsDir.resolve(filename).normalize();
            if (!targetPath.startsWith(receiptsDir)) {
                throw new IllegalArgumentException("Invalid receipt file path");
            }
            Files.copy(file.getInputStream(), targetPath, StandardCopyOption.REPLACE_EXISTING);
            return "/uploads/receipts/" + filename;
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Filesystem write unavailable for receipt ({}), encoding as Base64 data URL", ex.getMessage());
            String base64 = Base64.getEncoder().encodeToString(file.getBytes());
            return "data:" + safeMimeType + ";base64," + base64;
        }
    }

    private BookingResponse processReceiptUpload(Booking booking, MultipartFile file) throws IOException {
        String receiptUrl = saveReceiptFile(file);
        booking.setPaymentReceiptImageUrl(receiptUrl);
        if (booking.getStatus() == null || "PENDING_PAYMENT".equalsIgnoreCase(booking.getStatus())) {
            booking.setStatus("PENDING_APPROVAL");
            booking.setOrderStatus("PENDING_APPROVAL");
        }
        booking.setPaymentExpiresAt(null);
        Booking saved = bookingRepository.save(booking);
        return enrichBookingResponse(saved, bookingMapper.toResponse(saved));
    }

    private String validateReceiptFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("الملف المرفق فارغ");
        }
        if (file.getSize() > 10 * 1024 * 1024) {
            throw new IllegalArgumentException("حجم الصورة يجب ألا يتجاوز 10 ميجابايت");
        }
        String contentType = file.getContentType();
        if (contentType == null) {
            throw new IllegalArgumentException("نوع الملف المرفق يجب أن يكون صورة (PNG, JPG, JPEG, WEBP)");
        }
        String normalizedMime = contentType.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_RECEIPT_MIME_TYPES.contains(normalizedMime)) {
            throw new IllegalArgumentException("نوع الملف المرفق يجب أن يكون صورة (PNG, JPG, JPEG, WEBP)");
        }
        return "image/jpg".equals(normalizedMime) ? "image/jpeg" : normalizedMime;
    }

    private String extensionForMimeType(String mimeType) {
        return switch (mimeType) {
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> ".jpg";
        };
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public void deleteBooking(Long id) {
        Booking booking = bookingRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Booking", "id", id));
        bookingRepository.delete(booking);
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (Exception ex) {
                        log.warn("Post-commit action failed: {}", ex.getMessage());
                    }
                }
            });
        } else {
            try {
                action.run();
            } catch (Exception ex) {
                log.warn("Notification dispatch failed: {}", ex.getMessage());
            }
        }
    }

    private Hall getActiveHallForUpdate(Long hallId) {
        Hall hall = hallRepository.findByIdForUpdate(hallId)
                .or(() -> hallRepository.findById(hallId))
                .orElseThrow(() -> new ResourceNotFoundException("Hall", "id", hallId));
        if (Boolean.FALSE.equals(hall.getIsActive())) {
            throw new IllegalArgumentException("Hall is currently inactive for reservations");
        }
        return hall;
    }

    private void validateTiming(Hall hall, String bookingType, int startHour, int endHour) {
        if (startHour >= endHour) {
            throw new IllegalArgumentException("Start hour must be strictly before end hour");
        }
        int open = hall.getOpenHour() != null ? hall.getOpenHour() : 0;
        int close = hall.getCloseHour() != null ? hall.getCloseHour() : 24;
        if (startHour < open || endHour > close) {
            throw new IllegalArgumentException(String.format(
                    "Booking hours (%d-%d) outside hall operating hours (%d-%d)",
                    startHour, endHour, open, close));
        }
        if (isAzaBooking(bookingType)) {
            if (startHour < DHUHR_START_HOUR || endHour > MAGHRIB_CUTOFF_HOUR) {
                throw new IllegalArgumentException(
                        "مواعيد حجز العزاء متاحة فقط من وقت صلاة الظهر (" + DHUHR_START_HOUR
                        + ":00) حتى وقت أذان المغرب (" + MAGHRIB_CUTOFF_HOUR + ":00)");
            }
        }
    }

    private boolean isAzaBooking(String bookingType) {
        if (bookingType == null) {
            return false;
        }
        String normalized = bookingType.trim().toLowerCase();
        return "3aza".equals(normalized) || "aza".equals(normalized) || normalized.contains("عزاء");
    }

    private int resolveDaysCount(String bookingType) {
        return isAzaBooking(bookingType) ? AZA_DAYS_COUNT : 1;
    }

    private void validateDateRangeAvailability(
            Hall hall, LocalDate startDate, LocalDate endDate, int startHour, int endHour, Long excludeBookingId) {
        if (startDate != null && startDate.isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("لا يمكن الحجز في تاريخ فائت (" + startDate + ")");
        }
        validateDateRangeAvailabilityExcludingPastCheck(hall, startDate, endDate, startHour, endHour, excludeBookingId);
    }

    private void validateDateRangeAvailabilityExcludingPastCheck(
            Hall hall, LocalDate startDate, LocalDate endDate, int startHour, int endHour, Long excludeBookingId) {
        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            validateBlackouts(hall, date, startHour, endHour);
            validateConflictsWithBuffer(hall, date, startHour, endHour, excludeBookingId);
        }
    }

    private void validateBlackouts(Hall hall, LocalDate date, int startHour, int endHour) {
        List<HallBlackout> blackouts = blackoutRepository.findAllByHallIdAndBlackoutDate(hall.getId(), date);
        for (HallBlackout b : blackouts) {
            if (b.getStartHour() == null || b.getEndHour() == null) {
                String msg = b.getReason() != null ? b.getReason() : "صيانة أو مناسبة رسمية";
                throw new BookingConflictException("القاعة محجوبة بالكامل في هذا التاريخ (" + date + "): " + msg);
            }
            if (startHour < b.getEndHour() && endHour > b.getStartHour()) {
                throw new BookingConflictException("الوقت المحدد يتعارض مع فترة محجوبة في (" + date + "): " + b.getReason());
            }
        }
    }

    private void validateConflictsWithBuffer(Hall hall, LocalDate date, int startHour, int endHour, Long excludeBookingId) {
        int buffer = hall.getBufferHours() != null ? hall.getBufferHours() : 1;
        List<Booking> conflicts = excludeBookingId != null
                ? bookingRepository.findConflictingBookingsWithBufferExcluding(
                        hall.getId(), excludeBookingId, date, startHour, endHour, buffer)
                : bookingRepository.findConflictingBookingsWithBuffer(
                        hall.getId(), date, startHour, endHour, buffer);
        if (!conflicts.isEmpty()) {
            throw new BookingConflictException("الوقت المحدد محجوز أو قيد المراجعة بالفعل أو يتعارض مع فترة التجهيز الإلزامية في تاريخ " + date);
        }
    }

    private Booking initBookingFromRequest(
            Hall hall, User user, CreateBookingRequest req, int daysCount, LocalDate endDate) {
        int duration = req.getEndHour() - req.getStartHour();
        BigDecimal total = BigDecimal.valueOf((long) duration * daysCount).multiply(hall.getHourlyRate());
        return Booking.builder()
                .code(generateUniqueCode()).hall(hall).user(user)
                .fullName(req.getFullName()).nationalId(req.getNationalId()).phone(req.getPhone())
                .secondaryPhone(req.getSecondaryPhone()).email(req.getEmail())
                .bookingType(req.getBookingType()).eventDate(req.getEventDate())
                .endDate(endDate).daysCount(daysCount)
                .startHour(req.getStartHour()).endHour(req.getEndHour()).durationHours(duration)
                .appliedBufferHours(hall.getBufferHours()).hourlyRate(hall.getHourlyRate())
                .totalAmount(total)
                .currency(hall.getCurrency()).notes(req.getNotes())
                .paymentReceiptImageUrl(req.getPaymentReceiptImageUrl())
                .build();
    }

    private Booking initBookingFromAdmin(
            Hall hall, AdminCreateBookingRequest req, int daysCount, LocalDate endDate) {
        int duration = req.getEndHour() - req.getStartHour();
        BigDecimal total = BigDecimal.valueOf((long) duration * daysCount).multiply(hall.getHourlyRate());
        return Booking.builder()
                .code(generateUniqueCode()).hall(hall).user(null)
                .fullName(req.getFullName()).nationalId(req.getNationalId()).phone(req.getPhone())
                .secondaryPhone(req.getSecondaryPhone()).email(req.getEmail())
                .bookingType(req.getBookingType()).eventDate(req.getEventDate())
                .endDate(endDate).daysCount(daysCount)
                .startHour(req.getStartHour()).endHour(req.getEndHour()).durationHours(duration)
                .appliedBufferHours(hall.getBufferHours()).hourlyRate(hall.getHourlyRate())
                .totalAmount(total)
                .currency(hall.getCurrency()).notes(req.getNotes())
                .paymentReceiptImageUrl(req.getPaymentReceiptImageUrl())
                .build();
    }

    private User resolveCurrentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            return null;
        }
        String name = auth.getName();
        return userRepository.findByPhone(name)
                .or(() -> userRepository.findByEmail(name)).orElse(null);
    }

    private String normalizeStatus(String status) {
        String upper = status.trim().toUpperCase(Locale.ROOT);
        if ("APPROVED".equals(upper)) {
            return "CONFIRMED";
        }
        return upper;
    }

    private void validateStatusTransition(String status) {
        if (!ALLOWED_STATUSES.contains(status)) {
            throw new IllegalArgumentException("Invalid booking status: " + status);
        }
    }

    private String generateUniqueCode() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        Random random = new SecureRandom();
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder sb = new StringBuilder("DAR-");
            for (int i = 0; i < 6; i++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String code = sb.toString();
            if (bookingRepository.findByCode(code).isEmpty()) {
                return code;
            }
        }
        return "DAR-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    private BookingResponse enrichBookingResponse(Booking booking, BookingResponse resp) {
        if (resp == null || booking == null) {
            return resp;
        }
        boolean isAza = isAzaBooking(booking.getBookingType());
        LocalDate start = booking.getEventDate() != null ? booking.getEventDate() : resp.getEventDate();
        if (start != null) {
            LocalDate end = booking.getEndDate();
            if (end == null || end.isBefore(start) || (isAza && end.isEqual(start))) {
                end = isAza ? start.plusDays(AZA_DAYS_COUNT - 1L) : start;
            }
            List<LocalDate> reservedDates = new ArrayList<>();
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                reservedDates.add(d);
            }
            resp.setEventDate(start);
            resp.setEndDate(end);
            resp.setReservedDates(reservedDates);
            resp.setDaysCount(isAza ? AZA_DAYS_COUNT : Math.max(1, reservedDates.size()));
        }
        int sh = booking.getStartHour() != null ? booking.getStartHour() : (isAza ? DHUHR_START_HOUR : 18);
        int eh = booking.getEndHour() != null ? booking.getEndHour() : (isAza ? MAGHRIB_CUTOFF_HOUR : 22);
        resp.setEventLabel(isAza ? "عزاء (3 أيام)" : "عقد قران");
        if (isAza && sh == DHUHR_START_HOUR && eh == MAGHRIB_CUTOFF_HOUR) {
            resp.setFormattedTimeRange("من 12:00 ظهراً (الظهر) إلى 06:00 مساءً (المغرب)");
        } else {
            resp.setFormattedTimeRange("من " + formatHourAr(sh) + " إلى " + formatHourAr(eh));
        }
        resp.setOrderStatus(booking.getOrderStatus() != null ? booking.getOrderStatus() : booking.getStatus());
        resp.setPaymentReceiptImageUrl(booking.getPaymentReceiptImageUrl());
        return resp;
    }

    private List<BookingResponse> enrichBookingResponseList(List<Booking> bookings, List<BookingResponse> responses) {
        if (responses == null || bookings == null) {
            return responses;
        }
        for (int i = 0; i < Math.min(bookings.size(), responses.size()); i++) {
            enrichBookingResponse(bookings.get(i), responses.get(i));
        }
        return responses;
    }

    private String formatHourAr(int hour) {
        int h12 = hour % 12;
        if (h12 == 0) h12 = 12;
        String period = (hour >= 12 && hour < 24) ? "م" : "ص";
        return String.format("%02d:00 %s", h12, period);
    }
}
