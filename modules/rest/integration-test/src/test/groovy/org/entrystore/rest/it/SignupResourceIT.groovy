/*
 * Copyright (c) 2007-2026 MetaSolutions AB
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.entrystore.rest.it

import com.icegreen.greenmail.util.GreenMail
import groovy.json.JsonOutput
import org.apache.commons.lang3.RandomStringUtils
import org.entrystore.rest.it.util.EntryStoreClient
import org.entrystore.rest.it.util.UserUtil

import jakarta.mail.internet.InternetAddress

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import static com.icegreen.greenmail.util.ServerSetupTest.SMTP
import static java.net.HttpURLConnection.HTTP_BAD_REQUEST
import static java.net.HttpURLConnection.HTTP_CONFLICT
import static java.net.HttpURLConnection.HTTP_CREATED
import static java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_SEE_OTHER
import static java.net.HttpURLConnection.HTTP_UNAVAILABLE
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import static org.entrystore.rest.springboot.filter.CacheControlFilter.CACHE_CONTROL_CREDENTIALS

class SignupResourceIT extends BaseSpec {

	static def newPassword = 'newPass12345'
	static def grecaptcharesponse = 'anything'
	static def firstName = 'First'
	static def lastName = 'Last'

	static GreenMail greenMail = new GreenMail(SMTP)

	private static String signupBody(String email, Map overrides = [:]) {
		JsonOutput.toJson([
			firstname         : firstName,
			lastname          : lastName,
			email             : email,
			password          : newPassword,
			grecaptcharesponse: grecaptcharesponse
		] + overrides)
	}

	def setupSpec() {
		EntryStoreClient.snapshotCreds()
		EntryStoreClient.creds.put('userSignupNoConfirm@test.com', newPassword)
		EntryStoreClient.creds.put('userSignupCustomPropsConfirm@test.com', newPassword)
		EntryStoreClient.creds.put('userSignupCustomPropsFormConfirm@test.com', newPassword)
		greenMail.start()
	}

	def cleanup() {
		greenMail.purgeEmailFromAllMailboxes()
	}

	def cleanupSpec() {
		EntryStoreClient.restoreCreds()
		greenMail.stop()
	}

	// TODO: should we not allow to signup if you are logged in, or if you are a non-admin user?

	def "POST /auth/signup should fail if the data sent to server is said to be JSON but is not JSON"() {
		given:
		def requestBody = 'foo'

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
	}

	def "POST /auth/signup should fail if the data sent to server is larger than 32KB"() {
		given:
		def username = RandomStringUtils.secure().nextAlphabetic(32769)
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/signup/confirm should fail if the JSON data sent to server is larger than 32KB"() {
		given:
		def requestBody = JsonOutput.toJson([confirm: 'x' * 32769, email: 'userSignup@test.com', password: newPassword])

		when:
		def confirmConn = EntryStoreClient.postRequest('/auth/signup/confirm', requestBody)

		then:
		confirmConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/signup/confirm should fail if the form data sent to server is larger than 32KB"() {
		given:
		def requestBody = createFormBody([confirm: 'x' * 32769, email: 'userSignup@test.com', password: newPassword])

		when:
		def confirmConn = EntryStoreClient.postRequest('/auth/signup/confirm', requestBody, 'admin',
			'application/x-www-form-urlencoded')

		then:
		confirmConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/signup should accept a chunked body within 32KB"() {
		given:
		def username = 'userSignupChunked@test.com'
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody, 'admin', 'application/json',
			EntryStoreClient.CHUNKED)

		then:
		signupConn.getResponseCode() == HTTP_OK
		signupConn.inputStream.text.contains('<div>A confirmation message was sent to ' + username.toLowerCase() + '</div>')
		// The mail is sent asynchronously; wait for it so that it does not land in the next test's mailbox.
		greenMail.waitForIncomingEmail(5000, 1)
	}

	def "POST /auth/signup should send an email with generated token to a new user"() {
		given:
		def username = 'userSignup@test.com'
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_OK
		signupConn.getContentType().contains('text/html')
		signupConn.inputStream.text.contains('<div>A confirmation message was sent to ' + username.toLowerCase() + '</div>')
		greenMail.waitForIncomingEmail(5000, 1)
		def messages = greenMail.getReceivedMessages()
		messages.size() == 1
		def message = messages[0]
		message.getFrom().contains(new InternetAddress('info@meta.se'))
		message.getSubject() == 'User sign-up request'
		message.getAllRecipients().contains(new InternetAddress(username.toLowerCase()))
		def token = extractConfirmationToken(greenMail)
		token ==~ /[a-zA-Z0-9]{16}/
		// No entrystore.auth.confirmation.url.signup in the IT config: the link stays on the backend page.
		def content = message.getContent().toString()
		content.contains(EntryStoreClient.baseUrl + '/auth/signup?confirm=' + token)
		content.contains('Welcome to EntryStore TEST!')
		!content.contains('already exists')
	}

	def "POST /auth/signup should send an email with generated token to a new user when posted as an html form"() {
		given:
		def username = 'userSignupForm@test.com'
		def bodyParams = createFormBody([firstname: firstName, lastname: lastName, email: username, password: newPassword, 'g-recaptcha-response': grecaptcharesponse])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_OK
		signupConn.getContentType().contains('text/html')
		signupConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase())
		greenMail.waitForIncomingEmail(5000, 1)
		def messages = greenMail.getReceivedMessages()
		messages.size() == 1
		def message = messages[0]
		message.getFrom().contains(new InternetAddress('info@meta.se'))
		message.getSubject() == 'User sign-up request'
		message.getAllRecipients().contains(new InternetAddress(username))
		def token = extractConfirmationToken(greenMail)
		token ==~ /[a-zA-Z0-9]{16}/
	}

	def "POST /auth/signup should not send an email when the password does not meet requirements"() {
		given:
		def username = 'userResetBadPassword@test.com'
		def requestBody = signupBody(username, [password: 'badPass'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email when a long enough password breaks a configured rule"() {
		given:
		def username = 'userSignupRuleViolation@test.com'
		// Long enough and meets the default rules, but entrystore-it.properties adds a custom rule that
		// rejects whitespace
		def requestBody = signupBody(username, [password: 'New pass1234'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup as an html form should not send an email when a long enough password breaks a default rule"() {
		given:
		def username = 'userSignupFormRuleViolation@test.com'
		def bodyParams = createFormBody([firstname: firstName, lastname: lastName, email: username,
			password: 'noDigitsHere', 'g-recaptcha-response': grecaptcharesponse])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email when the firstname does not meet requirements"() {
		given:
		def username = 'userResetBadFirstName@test.com'
		def requestBody = signupBody(username, [firstname: 'http://ab'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('Invalid name.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email when the lastname does not meet requirements"() {
		given:
		def username = 'userResetBadLastName@test.com'
		def requestBody = signupBody(username, [lastname: 'http://ab'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('Invalid name.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token to an user with invalid email"() {
		given:
		def username = 'userResetBadEmail@'
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('Invalid email address: ' + username.toLowerCase())
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters are missing - email"() {
		given:
		def requestBody = JsonOutput.toJson([
			firstname         : firstName,
			lastname          : lastName,
			password          : newPassword,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters in form are missing - email"() {
		given:
		def bodyParams = 'firstname=' + firstName + '&lastname=' + lastName + '&password=' + newPassword + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters are missing - password"() {
		given:
		def username = 'userResetNoPassword@test.com'
		def requestBody = JsonOutput.toJson([
			firstname         : firstName,
			lastname          : lastName,
			email             : username,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters in form are missing - password"() {
		given:
		def username = 'userResetNoPasswordForm@test.com'
		def bodyParams = 'firstname=' + firstName + '&lastname=' + lastName + '&email=' + username + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters are missing - grecaptcharesponse"() {
		given:
		def username = 'userResetNoRecaptcha@test.com'
		def requestBody = JsonOutput.toJson([
			firstname: firstName,
			lastname : lastName,
			email    : username,
			password : newPassword,
		])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('reCaptcha information missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters in form are missing - g-captcha-response"() {
		given:
		def username = 'userResetNoRecaptchaForm@test.com'
		def bodyParams = 'firstname=' + firstName + '&lastname=' + lastName + '&email=' + username + '&password=' + newPassword

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('reCaptcha information missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters are missing - firstname"() {
		given:
		def username = 'userResetNoFirstname@test.com'
		def requestBody = JsonOutput.toJson([
			lastname          : lastName,
			email             : username,
			password          : newPassword,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters in form are missing - firstname"() {
		given:
		def username = 'userResetNoFirstnameForm@test.com'
		def bodyParams = 'lastname=' + lastName + '&email=' + username + '&password=' + newPassword + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters are missing - lastname"() {
		given:
		def username = 'userResetNoLastname@test.com'
		def requestBody = JsonOutput.toJson([
			firstname         : firstName,
			email             : username,
			password          : newPassword,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token when required parameters in form are missing - lastname"() {
		given:
		def username = 'userResetNoLastnameForm@test.com'
		def bodyParams = 'firstname=' + firstName + '&email=' + username + '&password=' + newPassword + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should not send an email with generated token to a new user outside of whitelisted domains"() {
		given:
		def domain = 'notwhitelisted.com'
		def username = 'userSignup@' + domain
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == 417 // 417 Expectation Failed
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('The email domain is not allowed for sign-up: ' + domain)
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should answer as for a new user and send an account-exists notice without a link if the user already exists"() {
		given: 'an account made by sign-up, so it carries the name given then'
		def username = 'userSignupExisting@test.com'
		assert EntryStoreClient.postRequest('/auth/signup', signupBody(username)).getResponseCode() == HTTP_OK
		assert confirmSignup(extractConfirmationToken(greenMail)).getResponseCode() == HTTP_CREATED
		def newUsername = 'userSignupNotExisting@test.com'
		def newUserConn = EntryStoreClient.postRequest('/auth/signup', signupBody(newUsername))
		def newUserBody = newUserConn.inputStream.text.replace(newUsername.toLowerCase(), '<EMAIL>')
		assert greenMail.waitForIncomingEmail(5000, 2)
		greenMail.purgeEmailFromAllMailboxes()

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', signupBody(username, [firstname: 'Mallory', lastname: 'Someone']))

		then:
		signupConn.getResponseCode() == newUserConn.getResponseCode()
		signupConn.getContentType() == newUserConn.getContentType()
		signupConn.inputStream.text.replace(username.toLowerCase(), '<EMAIL>') == newUserBody
		newUserBody.contains('<div>A confirmation message was sent to <EMAIL></div>')
		greenMail.waitForIncomingEmail(5000, 1)
		!greenMail.waitForIncomingEmail(500, 2)
		def message = greenMail.getReceivedMessages()[0]
		message.getSubject() == 'Account already exists'
		message.getAllRecipients().contains(new InternetAddress(username.toLowerCase()))
		def content = message.getContent().toString()
		content.contains('Hi ' + firstName + ' ' + lastName + ',')
		content.contains('tried to sign up for EntryStore TEST with this email address')
		!content.contains('Mallory')
		!content.contains('?confirm=')
	}

	def "POST /auth/signup should answer as for a new user and send nothing if the user is disabled"() {
		given:
		def username = 'userSignupExistingDisabled@test.com'
		def user = UserUtil.createUser(username)
		assert EntryStoreClient.putRequest(user['resourceUri'].toString(), JsonOutput.toJson([disabled: 'true'])).getResponseCode() == HTTP_NO_CONTENT

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', signupBody(username))

		then: 'a disabled account can neither log in nor reset its password, which is all the notice suggests'
		signupConn.getResponseCode() == HTTP_OK
		signupConn.inputStream.text.contains('<div>A confirmation message was sent to ' + username.toLowerCase() + '</div>')
		!greenMail.waitForIncomingEmail(1000, 1)
	}

	def "POST /auth/signup should greet a nameless existing account with its address"() {
		given:
		def username = 'userSignupExistingNameless@test.com'
		UserUtil.createUser(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', signupBody(username))

		then:
		signupConn.getResponseCode() == HTTP_OK
		greenMail.waitForIncomingEmail(5000, 1)
		def message = greenMail.getReceivedMessages()[0]
		message.getSubject() == 'Account already exists'
		def content = message.getContent().toString()
		content.contains('Hi ' + username.toLowerCase() + ',')
		!content.contains('?confirm=')
	}

	def "POST /auth/signup should answer 200 and send nothing when the mail server is down"() {
		given:
		def username = 'userSignupSmtpFailure@test.com'
		greenMail.stop()

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', signupBody(username))

		then:
		signupConn.getResponseCode() == HTTP_OK
		signupConn.inputStream.text.contains('<div>A confirmation message was sent to ' + username.toLowerCase() + '</div>')

		cleanup:
		// The background send fails fast with ECONNREFUSED against the closed port; see the same test in
		// PasswordResetResourceIT for the timing.
		Thread.sleep(2_000)
		greenMail.start()
		assert !greenMail.waitForIncomingEmail(200, 1)
		assert greenMail.getReceivedMessages().size() == 0
	}

	def "GET /auth/signup should respond with a HTML login page"() {
		when:
		def confirmConn = EntryStoreClient.getRequest('/auth/signup')

		then:
		confirmConn.getResponseCode() == HTTP_OK
		confirmConn.getContentType().contains('text/html')
		def html = confirmConn.inputStream.text
		html.contains('<input type=\"submit\" value=\"Sign-up\" />')
		html.contains('data-sitekey="it-recaptcha-site-key"')
	}

	def "GET /auth/signup with a valid token should show the confirmation page and create no account"() {
		given:
		def username = 'userSignupPageOnly@test.com'
		assert EntryStoreClient.postRequest('/auth/signup', signupBody(username)).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)

		when:
		def pageConn = EntryStoreClient.getRequest('/auth/signup?confirm=' + token, '', 'text/html')

		then: 'the page carries the token and a Confirm button, and asks for no credentials'
		pageConn.getResponseCode() == HTTP_OK
		pageConn.getHeaderField('Cache-Control') == CACHE_CONTROL_CREDENTIALS
		def html = pageConn.inputStream.text
		html.contains('action="/store/auth/signup/confirm"')
		html.contains('name="confirm" value="' + token + '"')
		html.contains('<input type="submit" value="Confirm"')
		!html.contains('name="password"')
		!html.contains('name="email"')

		and: 'confirming still creates the account, which an existing account or a used link would refuse'
		confirmSignup(token).getResponseCode() == HTTP_CREATED
	}

	def "POST /auth/signup/confirm should confirm creating new user after signing up with a valid token"() {
		given:
		def username = 'userSignupConfirm@test.com'
		def requestBody = signupBody(username)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_CREATED
		confirmConn.getContentType().contains('text/html')
		confirmConn.inputStream.text.contains('Sign-up successful.')
		greenMail.getReceivedMessages().size() == 1
	}

	def "POST /auth/signup/confirm should reject a token minted before an admin cleared the signup-tokens cache"() {
		given:
		def requestBody = signupBody('userSignupClearedCache@test.com')
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		assert EntryStoreClient.deleteRequest('/management/caches/signup-tokens', null).getResponseCode() == HTTP_NO_CONTENT

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_BAD_REQUEST
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('Invalid confirmation link.')
	}

	def "POST /auth/signup/confirm should confirm creating new user when the browser sends the cookie of an unknown session"() {
		given:
		def requestBody = signupBody('userSignupConfirmStaleCookie@test.com')
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmSignup(token, '', [Cookie: 'auth_token=unknownToken'])

		then:
		confirmConn.getResponseCode() == HTTP_CREATED
		confirmConn.inputStream.text.contains('Sign-up successful.')
		EntryStoreClient.expiredCookies(confirmConn, 'auth_token').keySet() == ['/store', '/store/'] as Set
	}

	def "POST /auth/signup/confirm should not confirm creating new user after signing up with an invalid token"() {
		given:
		def username = 'userSignupConfirmBadToken@test.com'
		def requestBody = signupBody(username)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		// Waited for, so it cannot arrive after cleanup() and land in the next test's mailbox.
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = 'something123'

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_BAD_REQUEST
		confirmConn.getContentType().contains('text/html')
		def body = confirmConn.errorStream.text
		body.contains('Invalid confirmation link.')
		body.contains('<a href="' + EntryStoreClient.baseUrl + '"')
	}

	def "POST /auth/signup/confirm should not confirm creating new user after signing up with already used token"() {
		given:
		def username = 'userSignupConfirmUsedToken@test.com'
		def requestBody = signupBody(username)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		assert confirmSignup(token).getResponseCode() == HTTP_CREATED

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_BAD_REQUEST
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('Invalid confirmation link.')
	}

	def "POST /auth/signup/confirm should not confirm if the user was created after the sign-up"() {
		given:
		def username = 'userSignupConfirmExisting@test.com'
		def requestBody = signupBody(username)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		UserUtil.createUser(username)

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_CONFLICT
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('User with submitted email address exists already.')
	}

	def "POST /auth/signup/confirm should not confirm user signup for another token that was generated before another user signup was successful"() {
		given:
		def username = 'userConfirmOldToken@test.com'
		def requestBody = signupBody(username)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def oldToken = extractConfirmationToken(greenMail)
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def newToken = extractConfirmationToken(greenMail, 1)
		assert confirmSignup(newToken).getResponseCode() == HTTP_CREATED

		when:
		def oldConfirmConn = confirmSignup(oldToken)

		then:
		oldConfirmConn.getResponseCode() == HTTP_CONFLICT
		oldConfirmConn.getContentType().contains('text/html')
		oldConfirmConn.errorStream.text.contains('User with submitted email address exists already.')
	}

	def "POST /auth/signup/confirm should not remove tokens of another user"() {
		given:
		def username1 = 'user1SignupOldToken@test.com'
		def request1Body = signupBody(username1)
		def username2 = 'user2SignupOldToken@test.com'
		def request2Body = signupBody(username2)

		assert EntryStoreClient.postRequest('/auth/signup', request1Body).getResponseCode() == HTTP_OK
		def user1Token = extractConfirmationToken(greenMail)
		assert EntryStoreClient.postRequest('/auth/signup', request2Body).getResponseCode() == HTTP_OK
		def user2Token = extractConfirmationToken(greenMail, 1)
		assert confirmSignup(user1Token).getResponseCode() == HTTP_CREATED

		when:
		def user2ConfirmConn = confirmSignup(user2Token)

		then:
		user2ConfirmConn.getResponseCode() == HTTP_CREATED
		user2ConfirmConn.getContentType().contains('text/html')
		user2ConfirmConn.inputStream.text.contains('Sign-up successful.')
	}

	def "POST /auth/signup/confirm should confirm user signup and redirect to provided permitted url"() {
		given:
		def urlSuccess = EntryStoreClient.origin + '/123'
		def username = 'userSignupSuccessUrlPermitted@test.com'
		def requestBody = signupBody(username, [urlsuccess: urlSuccess])
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_SEE_OTHER
		confirmConn.getHeaderField('Location') == urlSuccess
	}

	def "POST /auth/signup/confirm should confirm user signup and not redirect to provided not permitted url"() {
		given:
		def urlSuccess = 'https://example.org/store/blabla/999'
		def username = 'userSignupSuccessUrlNotPermitted@test.com'
		def requestBody = signupBody(username, [urlsuccess: urlSuccess])
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_CREATED
		confirmConn.getHeaderField('Location') == null
	}

	def "POST /auth/signup/confirm should not confirm user signup and redirect to failure url"() {
		given: 'the user was created after the sign-up'
		def username = 'userSignupFailureUrl@test.com'
		def urlfailure = EntryStoreClient.origin + '/123'
		def requestBody = signupBody(username, [urlfailure: urlfailure])
		assert EntryStoreClient.postRequest('/auth/signup', requestBody).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		UserUtil.createUser(username)

		when:
		def confirmConn = confirmSignup(token)

		then:
		confirmConn.getResponseCode() == HTTP_SEE_OTHER
		confirmConn.getHeaderField('Location') == urlfailure
	}

	def "POST /auth/signup should confirm creating new user with custom properties and new homecontext after signing up with a valid token"() {
		given:
		def username = 'userSignupCustomPropsConfirm@test.com'
		def requestBody = signupBody(username, [custom_foo: 'foo', custom_boo: 'boo'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		confirmSignup(token).getResponseCode() == HTTP_CREATED

		def info = EntryStoreClient.getRequest('/auth/user', username)
		def infoRespJson = JSON_PARSER.parseText(info.inputStream.text)
		def entryId = infoRespJson['id']

		def resourceConn = EntryStoreClient.getRequest('/_principals/resource/' + entryId)
		resourceConn.getResponseCode() == HTTP_OK
		def resourceRespJson = JSON_PARSER.parseText(resourceConn.inputStream.text)
		resourceRespJson != null
		resourceRespJson['homecontext'] != null
		resourceRespJson['customProperties']['foo'] == 'foo'
		resourceRespJson['customProperties']['boo'] == 'boo'
		resourceRespJson['name'] == username.toLowerCase()
	}

	def "POST /auth/signup should accept 50 custom properties"() {
		given:
		def customProperties = (1..50).collectEntries { ['custom_p' + it, 'v'] }
		def requestBody = signupBody('userSignupMaxCustomProps@test.com', customProperties)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_OK
		greenMail.waitForIncomingEmail(5000, 1)
		greenMail.getReceivedMessages().size() == 1
	}

	def "POST /auth/signup should reject more than 50 custom properties without sending an email"() {
		given:
		def customProperties = (1..51).collectEntries { ['custom_p' + it, 'v'] }
		def requestBody = signupBody('userSignupTooManyCustomProps@test.com', customProperties)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_BAD_REQUEST
		signupConn.getContentType().contains('text/html')
		signupConn.errorStream.text.contains('At most 50 custom properties are accepted.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/signup should confirm creating new user with custom properties after signing up with a valid token posted as an html form"() {
		given:
		def username = 'userSignupCustomPropsFormConfirm@test.com'
		def bodyParams = createFormBody([firstname: firstName, lastname: lastName, email: username, password: newPassword, 'g-recaptcha-response': grecaptcharesponse, custom_foo: 'foo', custom_boo: 'boo'])

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		signupConn.getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		confirmSignup(token).getResponseCode() == HTTP_CREATED

		def info = EntryStoreClient.getRequest('/auth/user', username)
		def infoRespJson = JSON_PARSER.parseText(info.inputStream.text)
		def entryId = infoRespJson['id']

		def resourceConn = EntryStoreClient.getRequest('/_principals/resource/' + entryId)
		resourceConn.getResponseCode() == HTTP_OK
		def resourceRespJson = JSON_PARSER.parseText(resourceConn.inputStream.text)
		resourceRespJson != null
		resourceRespJson['customProperties']['foo'] == 'foo'
		resourceRespJson['customProperties']['boo'] == 'boo'
		resourceRespJson['name'] == username.toLowerCase()
	}

	def "POST /auth/signup should not allow to login for the user before confirming the signup"() {
		given:
		def username = 'userSignupNoConfirm@test.com'
		def bodyParams = createFormBody([firstname: firstName, lastname: lastName, email: username, password: newPassword, 'g-recaptcha-response': grecaptcharesponse])

		when: "User signs up"
		assert EntryStoreClient.postRequest('/auth/signup', bodyParams, '', 'application/x-www-form-urlencoded').getResponseCode() == HTTP_OK

		then: "User should not be able to login before signup is confirmed"
		def loginBodyParams = createFormBody([auth_username: username, auth_password: newPassword])
		EntryStoreClient.postRequest('/auth/cookie', loginBodyParams, '', 'application/x-www-form-urlencoded').getResponseCode() == HTTP_UNAUTHORIZED

		when: "signup is confirmed"
		def token = extractConfirmationToken(greenMail)
		assert confirmSignup(token, '').getResponseCode() == HTTP_CREATED

		then: "User should be able to login"
		def info = EntryStoreClient.getRequest('/auth/user', username)
		info.getResponseCode() == HTTP_OK
		def infoRespJson = JSON_PARSER.parseText(info.inputStream.text)
		infoRespJson['id'] != null
		infoRespJson['user'] == username.toLowerCase()
	}

	def "POST /auth/signup should escape HTML in error messages to prevent injection"() {
		given:
		def maliciousEmail = '<script>alert(1)</script>'
		def requestBody = signupBody(maliciousEmail)

		when:
		def conn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		conn.getContentType().contains('text/html')
		def body = conn.errorStream.text
		!body.contains('<script>alert(1)</script>')
		body.contains('&lt;script&gt;alert(1)&lt;/script&gt;')
	}

	def "POST /auth/signup should return 503 when the reCaptcha verifier returns an upstream 5xx"() {
		given:
		def failStub = registerRecaptchaFailStub(502)

		def username = 'userSignupVerifierDown@test.com'
		def requestBody = signupBody(username)

		when:
		def signupConn = EntryStoreClient.postRequest('/auth/signup', requestBody)

		then:
		signupConn.getResponseCode() == HTTP_UNAVAILABLE
		signupConn.getContentType().contains('application/json')
		def body = JSON_PARSER.parseText(signupConn.errorStream.text)
		body['status'] == HTTP_UNAVAILABLE
		body['error'].toLowerCase().contains('unavailable')
		greenMail.getReceivedMessages().size() == 0
		wireMockServer.verify(1, postRequestedFor(urlPathEqualTo('/recaptcha/api/siteverify')))

		cleanup:
		wireMockServer.removeStub(failStub)
	}
}
