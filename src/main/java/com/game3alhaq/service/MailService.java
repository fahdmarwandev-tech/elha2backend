package com.game3alhaq.service;

import com.game3alhaq.entity.Booking;
import com.game3alhaq.entity.StaffEmail;
import com.game3alhaq.repository.StaffEmailRepository;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Mail Service for Game3 Al-Haq / Dar Monasbat platform.
 * Dispatches reservation alerts to configured mosque staff emails,
 * and booking confirmation / rejection emails to customers.
 */
@Slf4j
@Service
public class MailService {

    private final JavaMailSender mailSender;
    private final StaffEmailRepository staffEmailRepository;

    @Value("${spring.mail.username:}")
    private String fromEmail = "";

    private static final DateTimeFormatter AR_DATE_FORMAT =
            DateTimeFormatter.ofPattern("EEEE، d MMMM yyyy", Locale.forLanguageTag("ar"));

    public record BookingMailPayload(
            String code,
            String fullName,
            String email,
            String phone,
            String nationalId,
            String bookingType,
            String hallName,
            LocalDate eventDate,
            LocalDate endDate,
            Integer startHour,
            Integer endHour,
            Integer durationHours,
            BigDecimal totalAmount,
            String currency,
            String notes,
            String status,
            boolean hasReceipt
    ) {
        public static BookingMailPayload from(Booking booking, String resolvedHallName) {
            if (booking == null) return null;
            String hall = resolvedHallName;
            if (hall == null || hall.isBlank()) {
                try {
                    hall = booking.getHall() != null ? booking.getHall().getName() : "قاعة المجلس العام";
                } catch (Exception ignored) {
                    hall = "قاعة المجلس العام";
                }
            }
            return new BookingMailPayload(
                    booking.getCode(),
                    booking.getFullName(),
                    booking.getEmail(),
                    booking.getPhone(),
                    booking.getNationalId(),
                    booking.getBookingType(),
                    hall,
                    booking.getEventDate(),
                    booking.getEndDate(),
                    booking.getStartHour(),
                    booking.getEndHour(),
                    booking.getDurationHours(),
                    booking.getTotalAmount(),
                    booking.getCurrency(),
                    booking.getNotes(),
                    booking.getStatus(),
                    booking.getPaymentReceiptImageUrl() != null && !booking.getPaymentReceiptImageUrl().isBlank()
            );
        }
    }

    public MailService(@Autowired(required = false) JavaMailSender mailSender,
                       @Autowired(required = false) StaffEmailRepository staffEmailRepository) {
        this.mailSender = mailSender;
        this.staffEmailRepository = staffEmailRepository;
    }

    /**
     * Dispatches a new pending reservation alert email to every email address
     * configured in the staff_emails table when a user submits a booking with transfer proof.
     */
    @Async
    public void sendNewPendingBookingAlertToStaff(BookingMailPayload payload) {
        if (!canSendPayload(payload)) {
            log.info("Skipping new pending booking staff alert: mailSender not configured or payload invalid.");
            return;
        }
        if (staffEmailRepository == null) {
            log.warn("StaffEmailRepository not available; cannot notify staff for booking {}", payload.code());
            return;
        }
        try {
            List<StaffEmail> staffList = staffEmailRepository.findAll();
            if (staffList.isEmpty()) {
                log.warn("No staff emails configured in staff_emails table; skipping alert for booking {}", payload.code());
                return;
            }
            for (StaffEmail staff : staffList) {
                if (staff != null && staff.getEmail() != null && !staff.getEmail().isBlank()) {
                    String staffEmailAddr = staff.getEmail().trim();
                    try {
                        sendHtmlPendingStaffAlert(payload, staffEmailAddr);
                        log.info("Pending booking alert email dispatched to staff: {} for booking: {}",
                                staffEmailAddr, payload.code());
                    } catch (Exception ex) {
                        log.warn("Failed to dispatch pending booking alert to staff {}: {}",
                                staffEmailAddr, ex.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to retrieve staff emails for pending booking alert {}: {}", payload.code(), e.getMessage());
        }
    }

    /**
     * Sends booking confirmation HTML email to the customer and staff list
     * once the admin approves/confirms the reservation.
     */
    @Async
    public void sendBookingConfirmation(BookingMailPayload payload) {
        if (!canSendPayload(payload)) {
            log.info("Skipping booking confirmation email: mailSender not available or payload invalid.");
            return;
        }

        // 1. Send confirmation email to the customer
        if (payload.email() != null && !payload.email().isBlank()) {
            String customerEmail = payload.email().trim();
            try {
                sendHtmlBookingConfirmation(payload, customerEmail, false);
                log.info("Booking confirmation email dispatched to customer: {} for booking: {}",
                        customerEmail, payload.code());
            } catch (Exception ex) {
                log.warn("Failed to dispatch booking confirmation email to customer {}: {}",
                        customerEmail, ex.getMessage());
            }
        }

        // 2. Notify configured staff emails of the confirmed booking
        if (staffEmailRepository != null) {
            try {
                List<StaffEmail> staffList = staffEmailRepository.findAll();
                String customerEmail = payload.email() != null ? payload.email().trim() : "";

                for (StaffEmail staff : staffList) {
                    if (staff != null && staff.getEmail() != null && !staff.getEmail().isBlank()) {
                        String staffEmailAddr = staff.getEmail().trim();
                        if (!staffEmailAddr.equalsIgnoreCase(customerEmail)) {
                            try {
                                sendHtmlBookingConfirmation(payload, staffEmailAddr, true);
                                log.info("Staff confirmation notice dispatched to: {} for booking: {}",
                                        staffEmailAddr, payload.code());
                            } catch (Exception ex) {
                                log.warn("Failed to dispatch booking confirmation to staff {}: {}",
                                        staffEmailAddr, ex.getMessage());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to retrieve staff emails for booking confirmation: {}", e.getMessage());
            }
        }
    }

    /**
     * Convenience overload for callers passing a Booking entity directly.
     */
    @Async
    public void sendBookingConfirmation(Booking booking) {
        sendBookingConfirmation(BookingMailPayload.from(booking, null));
    }

    /**
     * Sends a booking rejection HTML email to the customer when the admin rejects their reservation.
     */
    @Async
    public void sendBookingRejection(BookingMailPayload payload, String rejectionReason) {
        if (!canSendPayload(payload)) {
            log.info("Skipping booking rejection email: mailSender not available or payload invalid.");
            return;
        }
        if (payload.email() == null || payload.email().isBlank()) {
            log.info("Skipping booking rejection email for {}: customer email is blank.", payload.code());
            return;
        }

        String customerEmail = payload.email().trim();
        try {
            sendHtmlBookingRejection(payload, customerEmail, rejectionReason);
            log.info("Booking rejection email dispatched to customer: {} for booking: {}",
                    customerEmail, payload.code());
        } catch (Exception ex) {
            log.warn("Failed to dispatch booking rejection email to customer {}: {}",
                    customerEmail, ex.getMessage());
        }
    }

    /**
     * Sends password reset OTP email to user.
     */
    @Async
    public void sendPasswordResetOtp(String toEmail, String otpCode) {
        if (!canSendOtp(toEmail, otpCode)) {
            return;
        }
        try {
            sendOtpHtmlMessage(toEmail, otpCode);
        } catch (Exception ex) {
            log.warn("Failed to send password reset OTP to {}: {}", toEmail, ex.getMessage());
        }
    }

    private boolean canSendPayload(BookingMailPayload payload) {
        if (mailSender == null) {
            log.info("JavaMailSender bean not configured. Skipping booking email.");
            return false;
        }
        return payload != null;
    }

    private boolean canSendOtp(String toEmail, String otpCode) {
        if (mailSender == null) {
            log.info("JavaMailSender bean not configured. Skipping reset OTP email.");
            return false;
        }
        return toEmail != null && !toEmail.isBlank() && otpCode != null && !otpCode.isBlank();
    }

    private String resolveSenderAddress() {
        return (fromEmail != null && !fromEmail.isBlank()) ? fromEmail.trim() : "noreply@game3alhaq.com";
    }

    private void sendHtmlPendingStaffAlert(BookingMailPayload payload, String recipientEmail) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(
                message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());

        helper.setFrom(resolveSenderAddress(), "جامع الحق — دار المناسبات");
        helper.setTo(recipientEmail.trim());

        String typeStr = resolveOccasionTitle(payload.bookingType());
        String subject = "[طلب حجز جديد - بانتظار المراجعة] " + typeStr
                + " — جامع الحق [" + escapeHtml(payload.code()) + "]";
        helper.setSubject(subject);

        String htmlContent = buildPendingStaffAlertHtml(payload);
        helper.setText(htmlContent, true);

        mailSender.send(message);
    }

    private void sendHtmlBookingConfirmation(BookingMailPayload payload, String recipientEmail, boolean isStaff) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(
                message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());

        helper.setFrom(resolveSenderAddress(), "جامع الحق — دار المناسبات");
        helper.setTo(recipientEmail.trim());

        String typeStr = resolveOccasionTitle(payload.bookingType());
        String subject = (isStaff ? "[إشعار إدارة - تم الاعتماد] حجز مؤكد: " : "تأكيد حجز ")
                + typeStr + " — جامع الحق [" + escapeHtml(payload.code()) + "]";
        helper.setSubject(subject);

        String htmlContent = buildBookingConfirmationHtml(payload, isStaff);
        helper.setText(htmlContent, true);

        mailSender.send(message);
    }

    private void sendHtmlBookingRejection(BookingMailPayload payload, String recipientEmail, String rejectionReason) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(
                message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());

        helper.setFrom(resolveSenderAddress(), "جامع الحق — دار المناسبات");
        helper.setTo(recipientEmail.trim());

        String typeStr = resolveOccasionTitle(payload.bookingType());
        String subject = "تحديث بخصوص طلب حجز " + typeStr
                + " — جامع الحق [" + escapeHtml(payload.code()) + "]";
        helper.setSubject(subject);

        String htmlContent = buildBookingRejectionHtml(payload, rejectionReason);
        helper.setText(htmlContent, true);

        mailSender.send(message);
    }

    private void sendOtpHtmlMessage(String toEmail, String otpCode) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(
                message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());

        helper.setFrom(resolveSenderAddress(), "جامع الحق — دار المناسبات");
        helper.setTo(toEmail.trim());
        helper.setSubject("رمز التحقق لإعادة تعيين كلمة المرور — جامع الحق");

        String html = buildLuxuryOtpHtml(otpCode);
        helper.setText(html, true);

        mailSender.send(message);
        log.info("Password reset OTP email sent successfully to: {}", toEmail);
    }

    private String formatDateDisplay(LocalDate eventDate, LocalDate endDate) {
        if (endDate != null && eventDate != null && !endDate.equals(eventDate)) {
            return eventDate + " إلى " + endDate + " (3 أيام متتالية)";
        } else if (eventDate != null) {
            try {
                return eventDate.format(AR_DATE_FORMAT);
            } catch (Exception e) {
                return eventDate.toString();
            }
        }
        return "الموعد المحدد";
    }

    private String buildNotesRow(String bookingType, String notes) {
        if (notes == null || notes.trim().isBlank()) return "";
        boolean isKatb = "katbketab".equalsIgnoreCase(bookingType);
        String notesLabel = isKatb ? "اسما العروسين:" : "اسم المتوفى رحمه الله:";
        return """
                              <tr>
                                <td style="color: #8EA3BF;">%s</td>
                                <td style="color: #FFE8B8; font-weight: 800;">%s</td>
                              </tr>
                """.formatted(notesLabel, escapeHtml(notes.trim()));
    }

    private String buildPendingStaffAlertHtml(BookingMailPayload b) {
        String customerName = escapeHtml(b.fullName() != null ? b.fullName() : "ضيفنا الكريم");
        String bookingCode = escapeHtml(b.code() != null ? b.code() : "HAQ-BOOKING");
        String occasionTitle = resolveOccasionTitle(b.bookingType());
        String hallName = escapeHtml(b.hallName() != null ? b.hallName() : "قاعة المجلس العام");
        String dateDisplay = formatDateDisplay(b.eventDate(), b.endDate());
        String timeDisplay = formatHoursDisplay(b.startHour(), b.endHour(), b.durationHours());
        String totalAmountStr = b.totalAmount() != null ? b.totalAmount().toPlainString() : "0.00";
        String currencyStr = escapeHtml(b.currency() != null ? b.currency() : "OMR");
        String phoneStr = escapeHtml(b.phone() != null ? b.phone() : "غير محدد");
        String emailStr = escapeHtml(b.email() != null ? b.email() : "غير محدد");
        String nationalIdStr = escapeHtml(b.nationalId() != null ? b.nationalId() : "غير محدد");
        String notesRow = buildNotesRow(b.bookingType(), b.notes());
        String receiptStatus = b.hasReceipt()
                ? "تم إرفاق صورة إيصال التحويل البنكي (متاحة للمعاينة في لوحة الإدارة)"
                : "لم يتم إرفاق إيصال";
        String replyToEmail = resolveSenderAddress();

        return """
            <!DOCTYPE html>
            <html lang="ar" dir="rtl">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>طلب حجز جديد بانتظار المراجعة - جامع الحق</title>
            </head>
            <body style="margin: 0; padding: 0; background-color: #050A14; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, 'Traditional Arabic', sans-serif; direction: rtl; text-align: right;">
              <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="background-color: #050A14; padding: 40px 15px;">
                <tr>
                  <td align="center">
                    <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="max-width: 600px; background-color: #0A1628; border: 1px solid #1E3A63; border-radius: 16px; overflow: hidden;">
                      <tr>
                        <td align="center" style="padding: 35px 30px 20px 30px; background: linear-gradient(180deg, #0D1A2D 0%%, #0A1628 100%%); border-bottom: 1px solid rgba(212, 175, 133, 0.3);">
                          <div style="font-size: 26px; font-weight: 900; color: #D4AF85; margin-bottom: 6px;">جامع الحق • دار المناسبات</div>
                          <div style="font-size: 12px; letter-spacing: 2px; color: #8EA3BF; font-weight: bold;">إشعار إداري — طلب حجز جديد بانتظار الاعتماد</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding: 30px 35px 25px 35px; color: #FAF7F0;">
                          <div style="text-align: center; margin-bottom: 20px;">
                            <span style="display: inline-block; background: rgba(245, 158, 11, 0.18); border: 1px solid #F59E0B; color: #FCD34D; padding: 6px 20px; border-radius: 20px; font-size: 12px; font-weight: 800;">
                              ● طلب حجز جديد معلق (بانتظار مراجعة الإيصال والاعتماد)
                            </span>
                          </div>
                          <h1 style="font-size: 21px; font-weight: 800; color: #FFFFFF; margin: 0 0 12px 0; text-align: center;">
                            تم تسجيل طلب حجز جديد باسم %s
                          </h1>
                          <p style="font-size: 14px; line-height: 1.7; color: #8EA3BF; margin: 0 0 24px 0; text-align: center;">
                            تم حجز الموعد مبدئياً وتعليقه (Pending) لحين مراجعة إيصال التحويل البنكي في لوحة تحكم الإدارة، واتخاذ قرار القبول (تأكيد الحجز) أو الرفض.
                          </p>
                          <div style="background: #050B14; border: 1px dashed #F59E0B; border-radius: 12px; padding: 18px 15px; text-align: center; margin: 0 0 24px 0;">
                            <div style="font-size: 12px; font-weight: bold; color: #8EA3BF; margin-bottom: 6px;">رمز طلب الحجز المعلق</div>
                            <div style="font-family: 'Courier New', Courier, monospace; font-size: 28px; font-weight: 900; letter-spacing: 4px; color: #FCD34D;">
                              %s
                            </div>
                          </div>
                          <div style="background-color: #060D1A; border: 1px solid #1E3A63; border-radius: 12px; padding: 18px 20px; margin-bottom: 22px;">
                            <div style="font-size: 13px; font-weight: 800; color: #D4AF85; margin-bottom: 14px; border-bottom: 1px solid #1E3A63; padding-bottom: 8px;">
                              تفاصيل طلب الحجز
                            </div>
                            <table width="100%%" border="0" cellspacing="0" cellpadding="6" style="font-size: 13px; line-height: 1.6;">
                              <tr><td style="color: #8EA3BF; width: 35%%;">نوع المناسبة:</td><td style="color: #FFE8B8; font-weight: 800;">%s</td></tr>
                              %s
                              <tr><td style="color: #8EA3BF;">القاعة:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التاريخ:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التوقيت والمدة:</td><td style="color: #FFE8B8; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">اسم صاحب الحجز:</td><td style="color: #FAF7F0;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">الرقم المدني:</td><td style="color: #FAF7F0; font-family: monospace;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">رقم الهاتف:</td><td style="color: #FAF7F0; font-family: monospace;" dir="ltr">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">البريد الإلكتروني:</td><td style="color: #FAF7F0; font-family: monospace;" dir="ltr">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">إثبات التحويل:</td><td style="color: #FCD34D; font-weight: 700;">%s</td></tr>
                            </table>
                          </div>
                          <div style="background: linear-gradient(135deg, #0D1A2D 0%%, #122849 100%%); border: 1px solid #F59E0B; border-radius: 12px; padding: 16px 20px; margin-bottom: 20px;">
                            <table width="100%%" border="0" cellspacing="0" cellpadding="0">
                              <tr>
                                <td style="color: #FAF7F0; font-size: 14px; font-weight: 700;">المبلغ المحول المطلوب مطابقته:</td>
                                <td align="left" style="color: #FCD34D; font-size: 22px; font-weight: 900;">
                                  %s <span style="font-size: 13px; font-weight: normal; color: #D4AF85;">%s</span>
                                </td>
                              </tr>
                            </table>
                          </div>
                          <p style="font-size: 12px; line-height: 1.7; color: #8EA3BF; text-align: center; margin: 0;">
                            يُرجى الدخول إلى لوحة تحكم إدارة الحجوزات لمراجعة إيصال التحويل وتأكيد أو رفض الطلب.
                          </p>
                        </td>
                      </tr>
                      <tr>
                        <td align="center" style="padding: 20px 30px; background-color: #060D1A; border-top: 1px solid #1E3A63; font-size: 11px; color: #8EA3BF;">
                          <div style="color: #D4AF85; font-weight: 700;">جامع الحق • الموالح الجنوبية — ولاية السيب</div>
                          <div style="margin-top: 6px;">البريد الرسمي للنظام: <a href="mailto:%s" style="color: #FFE8B8; text-decoration: none;">%s</a></div>
                        </td>
                      </tr>
                    </table>
                  </td>
                </tr>
              </table>
            </body>
            </html>
            """.formatted(
                customerName,
                bookingCode,
                occasionTitle,
                notesRow,
                hallName,
                dateDisplay,
                timeDisplay,
                customerName,
                nationalIdStr,
                phoneStr,
                emailStr,
                receiptStatus,
                totalAmountStr,
                currencyStr,
                replyToEmail,
                replyToEmail
        );
    }

    private String buildBookingConfirmationHtml(BookingMailPayload b, boolean isStaff) {
        String customerName = escapeHtml(b.fullName() != null ? b.fullName() : "ضيفنا الكريم");
        String bookingCode = escapeHtml(b.code() != null ? b.code() : "HAQ-BOOKING");
        String occasionTitle = resolveOccasionTitle(b.bookingType());
        String hallName = escapeHtml(b.hallName() != null ? b.hallName() : "قاعة المجلس العام");
        String dateDisplay = formatDateDisplay(b.eventDate(), b.endDate());
        String timeDisplay = formatHoursDisplay(b.startHour(), b.endHour(), b.durationHours());
        String totalAmountStr = b.totalAmount() != null ? b.totalAmount().toPlainString() : "0.00";
        String currencyStr = escapeHtml(b.currency() != null ? b.currency() : "OMR");
        String phoneStr = escapeHtml(b.phone() != null ? b.phone() : "غير محدد");
        String notesRow = buildNotesRow(b.bookingType(), b.notes());

        String statusBadgeText = isStaff
                ? "● إشعار حجز معتمد — إدارة ومسؤولي جامع الحق"
                : "● تم تأكيد الحجز والاعتماد بنجاح";
        String greetingHeader = isStaff
                ? "إشعار إداري: تم اعتماد حجز باسم " + customerName
                : "مرحباً " + customerName + "، تم اعتماد حجزكم المبارك!";
        String greetingParagraph = isStaff
                ? "السلام عليكم ورحمة الله وبركاته، نود إحاطتكم بأنه قد تم اعتماد وتأكيد الحجز في دار المناسبات وفق البيانات التالية:"
                : "السلام عليكم ورحمة الله وبركاته، يسر إدارة جامع الحق إفادتكم بأنه قد تمت مراجعة إيصال التحويل وتأكيد حجزكم في دار المناسبات وفق التفاصيل أدناه:";
        String replyToEmail = resolveSenderAddress();

        return """
            <!DOCTYPE html>
            <html lang="ar" dir="rtl">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>تأكيد الحجز - جامع الحق</title>
            </head>
            <body style="margin: 0; padding: 0; background-color: #050A14; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, 'Traditional Arabic', sans-serif; direction: rtl; text-align: right;">
              <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="background-color: #050A14; padding: 40px 15px;">
                <tr>
                  <td align="center">
                    <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="max-width: 600px; background-color: #0A1628; border: 1px solid #1E3A63; border-radius: 16px; overflow: hidden;">
                      <tr>
                        <td align="center" style="padding: 35px 30px 20px 30px; background: linear-gradient(180deg, #0D1A2D 0%%, #0A1628 100%%); border-bottom: 1px solid rgba(212, 175, 133, 0.3);">
                          <div style="font-size: 26px; font-weight: 900; color: #D4AF85; margin-bottom: 6px;">جامع الحق • دار المناسبات</div>
                          <div style="font-size: 12px; letter-spacing: 2px; color: #8EA3BF; font-weight: bold;">صرح إيماني ومنارة مجتمعية • ولاية السيب</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding: 30px 35px 20px 35px; color: #FAF7F0;">
                          <div style="text-align: center; margin-bottom: 20px;">
                            <span style="display: inline-block; background: rgba(16, 185, 129, 0.15); border: 1px solid #10B981; color: #34D399; padding: 6px 20px; border-radius: 20px; font-size: 12px; font-weight: 800;">
                              %s
                            </span>
                          </div>
                          <h1 style="font-size: 22px; font-weight: 800; color: #FFFFFF; margin: 0 0 12px 0; text-align: center;">
                            %s
                          </h1>
                          <p style="font-size: 14px; line-height: 1.7; color: #8EA3BF; margin: 0 0 25px 0; text-align: center;">
                            %s
                          </p>
                          <div style="background: #050B14; border: 1px dashed #D4AF85; border-radius: 12px; padding: 20px 15px; text-align: center; margin: 0 0 25px 0;">
                            <div style="font-size: 12px; font-weight: bold; color: #8EA3BF; margin-bottom: 6px;">رمز الحجز المعتمد (Booking Reference)</div>
                            <div style="font-family: 'Courier New', Courier, monospace; font-size: 28px; font-weight: 900; letter-spacing: 4px; color: #FFE8B8;">
                              %s
                            </div>
                            <div style="font-size: 11px; color: #8EA3BF; margin-top: 6px;">يُرجى إبراز هذا الرمز عند مراجعة إدارة الجامع أو الاستقبال</div>
                          </div>
                          <div style="background-color: #060D1A; border: 1px solid #1E3A63; border-radius: 12px; padding: 18px 20px; margin-bottom: 25px;">
                            <div style="font-size: 13px; font-weight: 800; color: #D4AF85; margin-bottom: 14px; border-bottom: 1px solid #1E3A63; padding-bottom: 8px;">
                              تفاصيل وبيانات الحجز
                            </div>
                            <table width="100%%" border="0" cellspacing="0" cellpadding="6" style="font-size: 13px; line-height: 1.6;">
                              <tr><td style="color: #8EA3BF; width: 35%%;">نوع المناسبة:</td><td style="color: #FFE8B8; font-weight: 800;">%s</td></tr>
                              %s
                              <tr><td style="color: #8EA3BF;">القاعة المخصصة:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التاريخ:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التوقيت والمدة:</td><td style="color: #FFE8B8; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">اسم صاحب الحجز:</td><td style="color: #FAF7F0;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">رقم الهاتف:</td><td style="color: #FAF7F0; font-family: monospace;" dir="ltr">%s</td></tr>
                            </table>
                          </div>
                          <div style="background: linear-gradient(135deg, #0D1A2D 0%%, #122849 100%%); border: 1px solid #D4AF85; border-radius: 12px; padding: 18px 22px; margin-bottom: 25px;">
                            <table width="100%%" border="0" cellspacing="0" cellpadding="0">
                              <tr>
                                <td style="color: #FAF7F0; font-size: 15px; font-weight: 700;">إجمالي المبلغ المدفوع:</td>
                                <td align="left" style="color: #FFE8B8; font-size: 24px; font-weight: 900;">
                                  %s <span style="font-size: 14px; font-weight: normal; color: #D4AF85;">%s</span>
                                </td>
                              </tr>
                            </table>
                          </div>
                          <div style="background-color: #060D1A; border: 1px solid #1E3A63; border-radius: 10px; padding: 14px 18px; margin-bottom: 25px; font-size: 12px; color: #8EA3BF; line-height: 1.7;">
                            <strong style="color: #D4AF85; display: block; margin-bottom: 4px;">توجيهات عامة:</strong>
                            • يُرجى التنسيق المسبق مع إدارة الجامع قبل الموعد لاستلام مفاتيح القاعة والترتيبات الصوتية.<br>
                            • المحافظة على وقار وسكينة بيت الله الحرام ونظافة مرافق القاعة والمجلس.<br>
                            • الالتزام بالمواعيد المحددة أعلاه لضمان انسيابية العمل وجاهزية القاعة للمناسبات اللاحقة.
                          </div>
                          <p style="font-size: 13px; line-height: 1.7; color: #8EA3BF; text-align: center; margin: 0;">
                            نسأل الله أن يجعل هذا المكان صرحاً للبر والخير والبركة.<br><br>
                            <span style="color: #D4AF85; font-size: 14px; font-weight: 800;">جامع الحق — الموالح الجنوبية، ولاية السيب</span>
                          </p>
                        </td>
                      </tr>
                      <tr>
                        <td align="center" style="padding: 22px 30px; background-color: #060D1A; border-top: 1px solid #1E3A63; font-size: 11px; color: #8EA3BF; line-height: 1.6;">
                          <div style="color: #D4AF85; font-weight: 700; margin-bottom: 4px;">جامع الحق • الصرح الإيماني والمنارة المجتمعية</div>
                          <div>المنطقة السابعة — الموالح الجنوبية — ولاية السيب، سلطنة عمان</div>
                          <div style="margin-top: 6px;">لأي استفسار يرجى مراسلتنا: <a href="mailto:%s" style="color: #FFE8B8; text-decoration: none;">%s</a></div>
                        </td>
                      </tr>
                    </table>
                  </td>
                </tr>
              </table>
            </body>
            </html>
            """.formatted(
                statusBadgeText,
                greetingHeader,
                greetingParagraph,
                bookingCode,
                occasionTitle,
                notesRow,
                hallName,
                dateDisplay,
                timeDisplay,
                customerName,
                phoneStr,
                totalAmountStr,
                currencyStr,
                replyToEmail,
                replyToEmail
        );
    }

    private String buildBookingRejectionHtml(BookingMailPayload b, String rejectionReason) {
        String customerName = escapeHtml(b.fullName() != null ? b.fullName() : "ضيفنا الكريم");
        String bookingCode = escapeHtml(b.code() != null ? b.code() : "HAQ-BOOKING");
        String occasionTitle = resolveOccasionTitle(b.bookingType());
        String hallName = escapeHtml(b.hallName() != null ? b.hallName() : "قاعة المجلس العام");
        String dateDisplay = formatDateDisplay(b.eventDate(), b.endDate());
        String timeDisplay = formatHoursDisplay(b.startHour(), b.endHour(), b.durationHours());
        String replyToEmail = resolveSenderAddress();

        String reasonBlock = "";
        if (rejectionReason != null && !rejectionReason.trim().isBlank()) {
            reasonBlock = """
                          <div style="background-color: rgba(225, 29, 72, 0.12); border: 1px solid rgba(244, 63, 94, 0.45); border-radius: 12px; padding: 14px 18px; margin-bottom: 22px; font-size: 13px; color: #FECDD3; line-height: 1.7;">
                            <strong style="color: #FDA4AF; display: block; margin-bottom: 4px;">ملاحظة الإدارة / سبب الرفض:</strong>
                            %s
                          </div>
                """.formatted(escapeHtml(rejectionReason.trim()));
        }

        return """
            <!DOCTYPE html>
            <html lang="ar" dir="rtl">
            <head>
              <meta charset="UTF-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <title>تحديث حالة طلب الحجز - جامع الحق</title>
            </head>
            <body style="margin: 0; padding: 0; background-color: #050A14; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, 'Traditional Arabic', sans-serif; direction: rtl; text-align: right;">
              <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="background-color: #050A14; padding: 40px 15px;">
                <tr>
                  <td align="center">
                    <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="max-width: 600px; background-color: #0A1628; border: 1px solid #1E3A63; border-radius: 16px; overflow: hidden;">
                      <tr>
                        <td align="center" style="padding: 35px 30px 20px 30px; background: linear-gradient(180deg, #0D1A2D 0%%, #0A1628 100%%); border-bottom: 1px solid rgba(212, 175, 133, 0.3);">
                          <div style="font-size: 26px; font-weight: 900; color: #D4AF85; margin-bottom: 6px;">جامع الحق • دار المناسبات</div>
                          <div style="font-size: 12px; letter-spacing: 2px; color: #8EA3BF; font-weight: bold;">صرح إيماني ومنارة مجتمعية • ولاية السيب</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding: 30px 35px 25px 35px; color: #FAF7F0;">
                          <div style="text-align: center; margin-bottom: 20px;">
                            <span style="display: inline-block; background: rgba(225, 29, 72, 0.18); border: 1px solid #F43F5E; color: #FDA4AF; padding: 6px 20px; border-radius: 20px; font-size: 12px; font-weight: 800;">
                              ● تعذّر اعتماد طلب الحجز (مرفوض)
                            </span>
                          </div>
                          <h1 style="font-size: 21px; font-weight: 800; color: #FFFFFF; margin: 0 0 12px 0; text-align: center;">
                            الأخ الفاضل / %s
                          </h1>
                          <p style="font-size: 14px; line-height: 1.7; color: #8EA3BF; margin: 0 0 22px 0; text-align: center;">
                            السلام عليكم ورحمة الله وبركاته، نأسف لإبلاغكم بأنه لم يتم اعتماد طلب الحجز الخاص بكم بعد المراجعة، وتمت إتاحة الموعد مجدداً في النظام.
                          </p>
                          %s
                          <div style="background: #050B14; border: 1px dashed #F43F5E; border-radius: 12px; padding: 16px 15px; text-align: center; margin: 0 0 22px 0;">
                            <div style="font-size: 12px; font-weight: bold; color: #8EA3BF; margin-bottom: 6px;">رمز الطلب</div>
                            <div style="font-family: 'Courier New', Courier, monospace; font-size: 24px; font-weight: 900; letter-spacing: 4px; color: #FDA4AF;">
                              %s
                            </div>
                          </div>
                          <div style="background-color: #060D1A; border: 1px solid #1E3A63; border-radius: 12px; padding: 18px 20px; margin-bottom: 22px;">
                            <table width="100%%" border="0" cellspacing="0" cellpadding="6" style="font-size: 13px; line-height: 1.6;">
                              <tr><td style="color: #8EA3BF; width: 35%%;">نوع المناسبة:</td><td style="color: #FFE8B8; font-weight: 800;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">القاعة:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التاريخ المطلوب:</td><td style="color: #FAF7F0; font-weight: 700;">%s</td></tr>
                              <tr><td style="color: #8EA3BF;">التوقيت:</td><td style="color: #FFE8B8; font-weight: 700;">%s</td></tr>
                            </table>
                          </div>
                          <p style="font-size: 13px; line-height: 1.7; color: #8EA3BF; text-align: center; margin: 0;">
                            في حال وجود أي استفسار أو رغبة في إعادة التقديم مع إيصال تحويل واضح، يُرجى التواصل مع إدارة الجامع عبر البريد:
                            <a href="mailto:%s" style="color: #FFE8B8; text-decoration: none;">%s</a>
                          </p>
                        </td>
                      </tr>
                      <tr>
                        <td align="center" style="padding: 20px 30px; background-color: #060D1A; border-top: 1px solid #1E3A63; font-size: 11px; color: #8EA3BF;">
                          <div style="color: #D4AF85; font-weight: 700;">جامع الحق • الموالح الجنوبية — ولاية السيب</div>
                        </td>
                      </tr>
                    </table>
                  </td>
                </tr>
              </table>
            </body>
            </html>
            """.formatted(
                customerName,
                reasonBlock,
                bookingCode,
                occasionTitle,
                hallName,
                dateDisplay,
                timeDisplay,
                replyToEmail,
                replyToEmail
        );
    }

    private String buildLuxuryOtpHtml(String otpCode) {
        String safeOtp = escapeHtml(otpCode);
        return """
            <!DOCTYPE html>
            <html lang="ar" dir="rtl">
            <head>
              <meta charset="UTF-8">
              <title>رمز التحقق - جامع الحق</title>
            </head>
            <body style="margin: 0; padding: 0; background-color: #050A14; font-family: -apple-system, sans-serif; direction: rtl; text-align: right;">
              <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="background-color: #050A14; padding: 40px 15px;">
                <tr>
                  <td align="center">
                    <table width="100%%" border="0" cellspacing="0" cellpadding="0" style="max-width: 550px; background-color: #0A1628; border: 1px solid #1E3A63; border-radius: 16px; overflow: hidden;">
                      <tr>
                        <td align="center" style="padding: 30px; background: #0D1A2D; border-bottom: 1px solid rgba(212, 175, 133, 0.3);">
                          <div style="font-size: 24px; font-weight: 800; color: #D4AF85;">جامع الحق</div>
                          <div style="font-size: 12px; color: #8EA3BF; margin-top: 4px;">استعادة وتعيين كلمة المرور</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding: 30px; color: #FAF7F0;">
                          <p style="font-size: 14px; color: #8EA3BF; text-align: center; margin-bottom: 20px;">
                            لقد تلقينا طلباً لإعادة تعيين كلمة المرور الخاصة بحسابكم على منصة جامع الحق. استخدم رمز التحقق التالي:
                          </p>
                          <div style="background: #050B14; border: 1px dashed #D4AF85; border-radius: 10px; padding: 20px; text-align: center; margin-bottom: 20px;">
                            <div style="font-family: monospace; font-size: 36px; font-weight: 900; letter-spacing: 10px; color: #FFE8B8;">
                              %s
                            </div>
                          </div>
                          <p style="font-size: 12px; color: #E11D48; text-align: center; margin-bottom: 20px;">
                            رمز التحقق صالح لمدة 15 دقيقة فقط للاستخدام لمرة واحدة.
                          </p>
                          <p style="font-size: 11px; color: #8EA3BF; text-align: center; margin: 0;">
                            إذا لم تطلب هذا الرمز، يُرجى تجاهل هذه الرسالة. حسابكم آمن تماماً.
                          </p>
                        </td>
                      </tr>
                    </table>
                  </td>
                </tr>
              </table>
            </body>
            </html>
            """.formatted(safeOtp);
    }

    private String resolveOccasionTitle(String bookingType) {
        if (bookingType == null) return "حجز قاعة";
        String t = bookingType.trim().toLowerCase();
        if (t.contains("3aza") || t.contains("aza") || t.contains("عزاء")) {
            return "مجلس عزاء (3 أيام)";
        }
        if (t.contains("katb") || t.contains("qaran") || t.contains("قران")) {
            return "عقد قران مبارك";
        }
        return "حجز مناسبة";
    }

    private String formatHoursDisplay(Integer startHour, Integer endHour, Integer durationHours) {
        if (startHour == null || endHour == null) {
            return "وفق الفترة المعتمدة";
        }
        String startStr = formatHourTo12h(startHour);
        String endStr = formatHourTo12h(endHour);
        int dur = durationHours != null ? durationHours : Math.max(1, endHour - startHour);
        return "من الساعة " + startStr + " إلى " + endStr + " (" + dur + " ساعات)";
    }

    private String formatHourTo12h(int hour24) {
        int h = hour24 % 24;
        if (h == 0) return "12:00 منتصف الليل";
        if (h == 12) return "12:00 ظهراً";
        if (h < 12) return h + ":00 صباحاً";
        return (h - 12) + ":00 مساءً";
    }

    private String escapeHtml(String input) {
        if (input == null) return "";
        return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
