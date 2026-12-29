/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package nu.fgv.membership.server.payment;

import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.mail.Mailer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.stream.Collectors;

/**
 * The emails about payments: the requests, the reminders and the receipt. They go to the spexare's address in
 * Spexregister, or the account's, in the language of the account with that address (spec 10). Someone without an account
 * is written to in Swedish, since Spexregister does not know their language, and so are the administrators.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class PaymentMails {

    private static final Logger log = LoggerFactory.getLogger(PaymentMails.class);
    private static final Locale LOCALE = Locale.of("sv");

    private final Mailer mailer;
    private final KeycloakAdmin keycloak;
    private final PaymentSettings properties;
    private final String webUrl;

    public PaymentMails(final Mailer mailer, final KeycloakAdmin keycloak, final PaymentSettings properties,
                        @org.springframework.beans.factory.annotation.Value("${membership.web-url}") final String webUrl) {
        this.mailer = mailer;
        this.keycloak = keycloak;
        this.properties = properties;
        this.webUrl = webUrl;
    }

    /**
     * What happened that the administrators are told about.
     */
    public enum Event {
        /**
         * A member says they have paid; the treasurer has to find the payment
         */
        REPORTED,
        /**
         * The shop told that someone paid; the membership counts already
         */
        ONLINE,
        /**
         * The shop told about a payment from someone who already was a member that year; a refund may be due
         */
        ALREADY_MEMBER
    }

    /**
     * Tells the administrators that a new account got the default access of its membership (spec 5.12).
     *
     * @param name  who, by name
     * @param years what the membership is for
     */
    public void newMemberNotice(final String name, final String years) {
        for (final String recipient : properties.notifyRecipients()) {
            try {
                mailer.send(recipient, mailer.text(LOCALE, "mail.payment.admin.new_member.subject", name),
                        mailer.text(LOCALE, "mail.payment.admin.new_member.body", name, years, webUrl + "/admin/users"));
            } catch (final MailException e) {
                log.error("Could not tell {} that {} got access", recipient, name, e);
            }
        }
    }

    /**
     * Tells the administrators that a payment was made or reported, whether by "I have paid" or from the shop.
     *
     * @param payer     who paid, by name
     * @param reference the payment request's reference, or the shop's order when nothing was recorded
     * @param years     what it is for
     * @param note      who paid on their behalf, or the shop's order, or null
     */
    public void adminNotice(final Event event, final String payer, final int amount, final String reference, final String years, final String note) {
        final String key = event.name().toLowerCase(Locale.ROOT);
        final String extra = note == null || note.isBlank() ? "" : mailer.text(LOCALE, "mail.payment.admin.note", note);

        for (final String recipient : properties.notifyRecipients()) {
            try {
                mailer.send(recipient, mailer.text(LOCALE, "mail.payment.admin." + key + ".subject", payer, amount),
                        mailer.text(LOCALE, "mail.payment.admin." + key + ".body", payer, amount, reference, years, extra, webUrl + "/treasurer/payments"));
            } catch (final MailException e) {
                log.error("Could not tell {} about a payment from {}", recipient, payer, e);
            }
        }
    }

    public void reminder(final Spexare spexare, final PaymentView request) {
        final Locale locale = localeOf(spexare);

        send(spexare, mailer.text(locale, "mail.payment.reminder.subject", request.reference()),
                mailer.text(locale, "mail.payment.reminder.body", request.amount(), request.reference(),
                        properties.swishNumber() == null ? "" : properties.swishNumber(), otherWays(locale), webUrl + "/membership/pay/" + request.id()));
    }

    /**
     * Tells someone that an account has been made for them, because they paid online. A separate message from the login
     * service has the link to choose a password.
     */
    public void accountCreated(final String userId, final String email) {
        try {
            mailer.send(email, mailer.text(LOCALE, "mail.account.subject"), mailer.text(LOCALE, "mail.account.body", webUrl));
        } catch (final MailException e) {
            log.error("Could not tell {} that an account was created", userId, e);
        }
    }

    /**
     * A request to pay with a personal link that the board made.
     */
    public boolean paymentLink(final Spexare spexare, final PaymentView request, final String link) {
        final Locale locale = localeOf(spexare);

        return sendLink(spexare, mailer.text(locale, "mail.link.subject"),
                mailer.text(locale, "mail.link.body", request.amount(), request.reference(), link, years(locale, request)));
    }

    /**
     * The account will be disabled on the payment deadline unless the year is paid (spec 5.14).
     *
     * @param deadline the day it is disabled, as text
     */
    public boolean unpaidWarning(final Spexare spexare, final PaymentView request, final String link, final String deadline, final int year) {
        final Locale locale = localeOf(spexare);

        return sendLink(spexare, mailer.text(locale, "mail.unpaid.warning.subject", String.valueOf(year)),
                mailer.text(locale, "mail.unpaid.warning.body", String.valueOf(year), deadline) + "\n\n" + renewalDetails(locale, request.amount(), request.reference(), link));
    }

    /**
     * The account was disabled because the year is not paid; paying enables it again (spec 5.14).
     */
    public boolean unpaidDisabled(final Spexare spexare, final PaymentView request, final String link, final int year) {
        final Locale locale = localeOf(spexare);

        return sendLink(spexare, mailer.text(locale, "mail.unpaid.disabled.subject"),
                mailer.text(locale, "mail.unpaid.disabled.body", String.valueOf(year)) + "\n\n" + renewalDetails(locale, request.amount(), request.reference(), link));
    }

    /**
     * The renewal reminder: the board's greeting, then the payment details and the personal link, which the board cannot
     * change.
     *
     * @param subject the subject the board wrote, or null for the default one in the member's language
     * @param intro   the greeting the board wrote, as it is (not a message pattern), or null for the default one
     */
    public boolean renewal(final Spexare spexare, final PaymentView request, final String link, final int year, final @Nullable String subject,
                           final @Nullable String intro) {
        final Locale locale = localeOf(spexare);

        return sendLink(spexare, subject != null ? subject : mailer.text(locale, "mail.renewal.subject"),
                (intro != null ? intro.strip() : mailer.text(locale, "mail.renewal.intro", String.valueOf(year))) + "\n\n" + renewalDetails(locale, request.amount(), request.reference(), link));
    }

    /**
     * The default subject, as the board sees it before it sends the reminders: in Swedish.
     */
    public String renewalSubject() {
        return mailer.text(LOCALE, "mail.renewal.subject");
    }

    public String renewalIntro(final int year) {
        return mailer.text(LOCALE, "mail.renewal.intro", String.valueOf(year));
    }

    public String renewalDetails(final int amount, final String reference, final String link) {
        return renewalDetails(LOCALE, amount, reference, link);
    }

    private String renewalDetails(final Locale locale, final int amount, final String reference, final String link) {
        return mailer.text(locale, "mail.renewal.details", amount, reference, link);
    }

    /**
     * What stands for the personal link in the preview of a renewal reminder.
     */
    public String renewalExampleLink() {
        return mailer.text(LOCALE, "mail.renewal.example-link");
    }

    private boolean sendLink(final Spexare spexare, final String subject, final String body) {
        if (spexare.email() == null || spexare.email().isBlank()) {
            return false;
        }
        try {
            mailer.send(spexare.email(), subject, body);
            return true;
        } catch (final MailException e) {
            log.error("Could not send a payment link to spexare {}", spexare.id(), e);
            return false;
        }
    }

    /**
     * The ways to pay besides Swish that are set: bankgiro, and a bank account for direct transfers.
     */
    private String otherWays(final Locale locale) {
        final StringBuilder ways = new StringBuilder();

        if (properties.bankgiro() != null && !properties.bankgiro().isBlank()) {
            ways.append('\n').append(mailer.text(locale, "mail.payment.bankgiro", properties.bankgiro()));
        }
        if (properties.bankAccount() != null && !properties.bankAccount().isBlank()) {
            ways.append('\n').append(mailer.text(locale, "mail.payment.bank-account", properties.bankAccount()));
        }
        return ways.toString();
    }

    public void receipt(final Spexare spexare, final PaymentView request) {
        final Locale locale = localeOf(spexare);

        send(spexare, mailer.text(locale, "mail.payment.receipt.subject"),
                mailer.text(locale, "mail.payment.receipt.body", request.amount(), request.reference(), years(locale, request)));
    }

    /**
     * What a request is for, each year once: a family has several memberships for it.
     */
    private String years(final Locale locale, final PaymentView request) {
        return request.memberships().stream().map(item -> item.lifetime() ? mailer.text(locale, "mail.payment.lifetime-from", String.valueOf(item.year()))
                : String.valueOf(item.year())).distinct().collect(Collectors.joining(", "));
    }

    /**
     * The language the person chose for their account: the one in hand, or else the one with their address. A mail is never
     * held back because the language could not be read.
     */
    private Locale localeOf(final Spexare spexare) {
        if (spexare.language() != null) {
            return Mailer.localeOf(spexare.language());
        }
        if (spexare.email() == null || spexare.email().isBlank()) {
            return LOCALE;
        }
        try {
            return Mailer.localeOf(keycloak.findUserByEmail(spexare.email().strip().toLowerCase(Locale.ROOT)).map(KeycloakUser::locale).orElse(null));
        } catch (final RuntimeException e) {
            log.warn("Could not read the language of {}, writing in Swedish", spexare.id(), e);
            return LOCALE;
        }
    }

    private void send(final Spexare spexare, final String subject, final String body) {
        if (spexare.email() == null || spexare.email().isBlank()) {
            log.warn("Spexare {} has no email address, could not send \"{}\"", spexare.id(), subject);
            return;
        }
        try {
            mailer.send(spexare.email(), subject, body);
        } catch (final MailException e) {
            log.error("Could not send \"{}\" to spexare {}", subject, spexare.id(), e);
        }
    }
}
