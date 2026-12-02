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
import static java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE
import static java.net.HttpURLConnection.HTTP_NOT_FOUND
import static java.net.HttpURLConnection.HTTP_NO_CONTENT
import static java.net.HttpURLConnection.HTTP_OK
import static java.net.HttpURLConnection.HTTP_SEE_OTHER
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import static java.net.HttpURLConnection.HTTP_UNAVAILABLE
import static org.entrystore.rest.springboot.filter.CacheControlFilter.CACHE_CONTROL_CREDENTIALS

class PasswordResetResourceIT extends BaseSpec {

	static def newPassword = 'newPass12345'
	static def grecaptcharesponse = 'anything'
	static def greenMail = new GreenMail(SMTP)

	private static String createPwResetBody(String email, String password = newPassword) {
		JsonOutput.toJson([
			email             : email,
			password          : password,
			grecaptcharesponse: grecaptcharesponse
		])
	}

	/** POST /_principals/groups rejects a name with an at sign, so the group is named through its name resource. */
	private static void nameGroup(String groupEntryId, String name) {
		def namePath = '/_principals/entry/' + groupEntryId + '/name'
		assert EntryStoreClient.putRequest(namePath, JsonOutput.toJson([name: name])).getResponseCode() == HTTP_NO_CONTENT
		assert JSON_PARSER.parseText(EntryStoreClient.getRequest(namePath).inputStream.text)['name'] == name
	}

	def setupSpec() {
		greenMail.start()
	}

	def cleanup() {
		greenMail.purgeEmailFromAllMailboxes()
	}

	def cleanupSpec() {
		greenMail.stop()
	}

	def "POST /auth/pwreset should fail if the data sent to server is said to be JSON but is not JSON"() {
		given:
		def requestBody = "foo"

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
	}

	def "POST /auth/pwreset should fail if the data sent to server is larger than 32KB"() {
		given:
		def username = RandomStringUtils.secure().nextAlphabetic(32769)
		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/pwreset/confirm should fail if the JSON data sent to server is larger than 32KB"() {
		given:
		def requestBody = JsonOutput.toJson([confirm: 'x' * 32769, email: 'user@test.com', password: newPassword])

		when:
		def confirmConn = EntryStoreClient.postRequest('/auth/pwreset/confirm', requestBody)

		then:
		confirmConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/pwreset/confirm should fail if the form data sent to server is larger than 32KB"() {
		given:
		def requestBody = createFormBody([confirm: 'x' * 32769, email: 'user@test.com', password: newPassword])

		when:
		def confirmConn = EntryStoreClient.postRequest('/auth/pwreset/confirm', requestBody, 'admin',
			'application/x-www-form-urlencoded')

		then:
		confirmConn.getResponseCode() == HTTP_ENTITY_TOO_LARGE
	}

	def "POST /auth/pwreset should accept a chunked body within 32KB"() {
		given:
		def username = 'noSuchUserChunked@test.com'

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', createPwResetBody(username), 'admin',
			'application/json', EntryStoreClient.CHUNKED)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase()
			+ ', if the user exists.')
	}

	def "POST /auth/pwreset should send an email with generated token to an existing user"() {
		given:
		def username = 'user@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase() + ', if the user exists.')
		// pwReset dispatches SMTP send + bcrypt asynchronously so the response and the email arrive
		// in O(constant) time regardless of account state; wait for the email before asserting on it.
		greenMail.waitForIncomingEmail(5000, 1)
		def messages = greenMail.getReceivedMessages()
		messages.size() == 1
		def message = messages[0]
		message.getFrom().contains(new InternetAddress('info@meta.se'))
		message.getSubject() == 'Password reset request'
		message.getAllRecipients().contains(new InternetAddress(username))
		def token = extractConfirmationToken(greenMail)
		token ==~ /[a-zA-Z0-9]{16}/
		// No entrystore.auth.confirmation.url.pwreset in the IT config: the link stays on the backend page.
		message.getContent().toString().contains(EntryStoreClient.baseUrl + '/auth/pwreset?confirm=' + token)
	}

	def "POST /auth/pwreset should send an email with generated token to an existing user when posted as an html form"() {
		given:
		def username = 'userForm@test.com'
		UserUtil.createUser(username)
		def bodyParams = createFormBody([email: username, password: newPassword, 'g-recaptcha-response': grecaptcharesponse])

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase() + ', if the user exists.')
		// pwReset dispatches SMTP send + bcrypt asynchronously so the response and the email arrive
		// in O(constant) time regardless of account state; wait for the email before asserting on it.
		greenMail.waitForIncomingEmail(5000, 1)
		def messages = greenMail.getReceivedMessages()
		messages.size() == 1
		def message = messages[0]
		message.getFrom().contains(new InternetAddress('info@meta.se'))
		message.getSubject() == 'Password reset request'
		message.getAllRecipients().contains(new InternetAddress(username.toLowerCase()))
		def token = extractConfirmationToken(greenMail)
		token ==~ /[a-zA-Z0-9]{16}/
	}

	def "POST /auth/pwreset should not send an email to a non-existing user"() {
		given:
		def username = 'userDoesNotExist@test.com'
		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase() + ', if the user exists.')
		!greenMail.waitForIncomingEmail(500, 1)
	}

	def "POST /auth/pwreset should answer as for an unknown user and send no email when the address is a group's name"() {
		given:
		def groupName = 'groupnamedlikeanaddress@test.com'
		nameGroup(createContext([:]), groupName)
		def requestBody = createPwResetBody(groupName)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + groupName + ', if the user exists.')
		!greenMail.waitForIncomingEmail(500, 1)
	}

	def "POST /auth/pwreset should not send an email with generated token when the password does not meet requirements"() {
		given:
		def username = 'userResetBadPassword@test.com'
		def requestBody = createPwResetBody(username, 'badPass')

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email when a long enough password breaks a configured rule"() {
		given:
		def username = 'userResetRuleViolation@test.com'
		UserUtil.createUser(username)
		// Long enough and meets the default rules, but entrystore-it.properties adds a custom rule that
		// rejects whitespace
		def requestBody = createPwResetBody(username, 'New pass1234')

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset as an html form should not send an email when a long enough password breaks a default rule"() {
		given:
		def username = 'userResetFormRuleViolation@test.com'
		UserUtil.createUser(username)
		def bodyParams = createFormBody([email: username, password: 'noDigitsHere', 'g-recaptcha-response': grecaptcharesponse])

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('The password must conform to the configured rules.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should check and set the password without its surrounding whitespace"() {
		given: "a conforming password padded with spaces, which the no-whitespace rule would reject as sent"
		def username = 'userResetPaddedPassword@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username, ' ' + newPassword + ' ')

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK

		when:
		def confirmConn = confirmPasswordReset(extractConfirmationToken(greenMail))

		then:
		confirmConn.getResponseCode() == HTTP_OK

		and: "the password without the padding logs in"
		def loginBody = createFormBody([auth_username: username, auth_password: newPassword])
		def loginConn = EntryStoreClient.postRequest('/auth/cookie', loginBody, '', 'application/x-www-form-urlencoded')
		loginConn.getResponseCode() == HTTP_OK
	}

	def "POST /auth/pwreset should not send an email with generated token to an user with invalid email"() {
		given:
		def username = 'userResetBadEmail@'
		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('Invalid email address: ' + username.toLowerCase())
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters are missing - email"() {
		given:
		def requestBody = JsonOutput.toJson([
			password          : newPassword,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters in form are missing - email"() {
		given:
		def bodyParams = 'password=' + newPassword + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters are missing - password"() {
		given:
		def username = 'userResetNoPassword@test.com'
		def requestBody = JsonOutput.toJson([
			email             : username,
			grecaptcharesponse: grecaptcharesponse
		])

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters in form are missing - password"() {
		given:
		def username = 'userResetNoPasswordForm@test.com'
		def bodyParams = 'email=' + username + '&g-recaptcha-response=' + grecaptcharesponse

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('One or more parameters are missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters are missing - grecaptcharesponse"() {
		given:
		def username = 'userResetNoRecaptcha@test.com'
		def requestBody = JsonOutput.toJson([
			email   : username,
			password: newPassword,
		])

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('reCaptcha information missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should not send an email with generated token when required parameters in form are missing - g-captcha-response"() {
		given:
		def username = 'userResetNoRecaptchaForm@test.com'
		def bodyParams = 'email=' + username + '&password=' + newPassword

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', bodyParams, null, 'application/x-www-form-urlencoded')

		then:
		resetPasswordConn.getResponseCode() == HTTP_BAD_REQUEST
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.errorStream.text.contains('reCaptcha information missing.')
		greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset should respond with the generic success body for a disabled user and not send an email"() {
		given:
		def username = 'userResetDisabled@test.com'
		def user = UserUtil.createUser(username)
		def resourceUri = user['resourceUri'].toString()
		def editRequestBody = JsonOutput.toJson([
			disabled: 'true'
		])
		assert EntryStoreClient.putRequest(resourceUri, editRequestBody).getResponseCode() == HTTP_NO_CONTENT
		// fetch resource details again
		def resourceConn2 = EntryStoreClient.getRequest(resourceUri)
		assert resourceConn2.getResponseCode() == HTTP_OK
		assert JSON_PARSER.parseText(resourceConn2.inputStream.text)['disabled'] == true

		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		// Response is byte-identical to the nonexistent-user case so account state is not leaked.
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase() + ', if the user exists.')
		!greenMail.waitForIncomingEmail(500, 1)
	}

	def "GET /auth/pwreset should not confirm password reset without providing a token"() {
		given:

		when:
		def confirmConn = EntryStoreClient.getRequest('/auth/pwreset')

		then:
		confirmConn.getResponseCode() == HTTP_OK
		confirmConn.getContentType().contains('text/html')
		def html = confirmConn.inputStream.text
		html.contains('<input type=\"submit\" value=\"Reset password\" />')
		html.contains('name="password"')
		html.contains('data-sitekey="it-recaptcha-site-key"')
	}

	def "GET /auth/pwreset with a valid token should show the confirmation page and change nothing"() {
		given: 'a logged-in user for whom a password reset was requested'
		def username = 'userResetPageOnly@test.com'
		def oldPassword = 'oldPass12345'
		UserUtil.createUserWithPassword(username, oldPassword)
		def oldLoginBody = createFormBody([auth_username: username, auth_password: oldPassword])
		def loginConn = EntryStoreClient.postRequest('/auth/cookie', oldLoginBody, '', 'application/x-www-form-urlencoded')
		assert loginConn.getResponseCode() == HTTP_OK
		def cookie = EntryStoreClient.findSetCookie(loginConn, 'auth_token')
		assert EntryStoreClient.postRequest('/auth/pwreset', createPwResetBody(username)).getResponseCode() == HTTP_OK
		// Mail 0 tells the user that the password was set
		def token = extractConfirmationToken(greenMail, 1)

		when:
		def pageConn = EntryStoreClient.getRequest('/auth/pwreset?confirm=' + token, '', 'text/html')

		then: 'the page carries the token and a Confirm button, and asks for no credentials'
		pageConn.getResponseCode() == HTTP_OK
		pageConn.getHeaderField('Cache-Control') == CACHE_CONTROL_CREDENTIALS
		def html = pageConn.inputStream.text
		html.contains('action="/store/auth/pwreset/confirm"')
		html.contains('name="confirm" value="' + token + '"')
		html.contains('<input type="submit" value="Confirm"')
		!html.contains('name="password"')
		!html.contains('name="email"')

		and: 'the session and the old password still work, and no password-change mail went out'
		EntryStoreClient.getRequest('/auth/user', null, null, [Cookie: cookie]).getResponseCode() == HTTP_OK
		EntryStoreClient.postRequest('/auth/cookie', oldLoginBody, '', 'application/x-www-form-urlencoded')
				.getResponseCode() == HTTP_OK
		!greenMail.waitForIncomingEmail(500, 3)

		and: 'the link can still be confirmed'
		confirmPasswordReset(token).getResponseCode() == HTTP_OK
	}

	def "POST /auth/pwreset/confirm should set the password chosen with the request, whatever password is posted"() {
		given:
		def username = 'userResetPostedPassword@test.com'
		def postedPassword = 'postedPass12345'
		UserUtil.createUser(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', createPwResetBody(username)).getResponseCode() == HTTP_OK
		def token = extractConfirmationToken(greenMail)
		def confirmBody = JsonOutput.toJson([confirm: token, email: username, password: postedPassword])

		when:
		def confirmConn = EntryStoreClient.postRequest('/auth/pwreset/confirm', confirmBody)

		then:
		confirmConn.getResponseCode() == HTTP_OK
		confirmConn.inputStream.text.contains('Password reset was successful.')

		and: 'the password chosen with the request logs in, the posted one does not'
		login(username, newPassword).getResponseCode() == HTTP_OK
		login(username, postedPassword).getResponseCode() == HTTP_UNAUTHORIZED
	}

	private static HttpURLConnection login(String username, String password) {
		def loginBody = createFormBody([auth_username: username, auth_password: password])
		return EntryStoreClient.postRequest('/auth/cookie', loginBody, '', 'application/x-www-form-urlencoded')
	}

	def "POST /auth/pwreset/confirm should confirm password reset for a valid token"() {
		given:
		def username = 'userResetConfirm@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_OK
		confirmConn.getContentType().contains('text/html')
		confirmConn.inputStream.text.contains('Password reset was successful.')
		greenMail.waitForIncomingEmail(5000, 2)
		def messages = greenMail.getReceivedMessages()
		messages.size() == 2
		def message = messages[1]
		message.getFrom().contains(new InternetAddress('info@meta.se'))
		message.getSubject() == 'Ditt lösenord har ändrats'
		message.getAllRecipients().contains(new InternetAddress(username.toLowerCase()))
	}

	def "POST /auth/pwreset/confirm should not confirm password reset for an invalid token"() {
		given:
		def username = 'userResetInvalidToken@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		// Even though this test ignores the real token, we must wait for the async dispatch to
		// deliver its email before continuing, otherwise the delayed email would land in the next
		// test's mailbox and be mistaken for that test's own confirmation.
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = "something123"

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_BAD_REQUEST
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('The confirmation token is invalid or has been used already.')
	}

	def "POST /auth/pwreset/confirm should not confirm password reset for a non-existing user"() {
		given:
		def username = 'userResetNotExisting@test.com'
		def user = UserUtil.createUser(username)
		def entryId = user['entryId'].toString()
		def requestBody = createPwResetBody(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		assert EntryStoreClient.deleteRequest('/_principals/entry/' + entryId).getResponseCode() == HTTP_NO_CONTENT
		assert EntryStoreClient.getRequest('/_principals/entry/' + entryId).getResponseCode() == HTTP_NOT_FOUND

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_NOT_FOUND
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('User with provided email address does not exist.')
	}

	def "POST /auth/pwreset/confirm should not confirm a password reset when the address has become a group's name"() {
		given:
		def username = 'userresetbecamegroup@test.com'
		def user = UserUtil.createUser(username)
		def entryId = user['entryId'].toString()
		assert EntryStoreClient.postRequest('/auth/pwreset', createPwResetBody(username)).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		assert EntryStoreClient.deleteRequest('/_principals/entry/' + entryId).getResponseCode() == HTTP_NO_CONTENT
		nameGroup(createContext([:]), username)

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_NOT_FOUND
		confirmConn.getContentType().contains('text/html')
		confirmConn.errorStream.text.contains('User with provided email address does not exist.')
	}

	def "POST /auth/pwreset/confirm should not confirm password reset for already used token"() {
		given:
		def username = 'userResetAlreadyUsedToken@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)
		assert confirmPasswordReset(token).getResponseCode() == HTTP_OK

		when:
		def confirmAgainConn = confirmPasswordReset(token)

		then:
		confirmAgainConn.getResponseCode() == HTTP_BAD_REQUEST
		confirmAgainConn.getContentType().contains('text/html')
		confirmAgainConn.errorStream.text.contains('The confirmation token is invalid or has been used already.')
	}

	def "POST /auth/pwreset/confirm should not confirm password reset for another token that was generated before a password change was successful"() {
		given:
		def username = 'userResetOldToken@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def oldToken = extractConfirmationToken(greenMail)
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 2)
		def newToken = extractConfirmationToken(greenMail, 1)
		assert confirmPasswordReset(newToken).getResponseCode() == HTTP_OK

		when:
		def oldConfirmConn = confirmPasswordReset(oldToken)

		then:
		oldConfirmConn.getResponseCode() == HTTP_BAD_REQUEST
		oldConfirmConn.getContentType().contains('text/html')
		oldConfirmConn.errorStream.text.contains('The confirmation token is invalid or has been used already.')
	}

	def "POST /auth/pwreset/confirm should not remove tokens of another user"() {
		given:
		def username1 = 'user1ResetOldToken@test.com'
		UserUtil.createUser(username1)
		def request1Body = createPwResetBody(username1)

		def username2 = 'user2ResetOldToken@test.com'
		UserUtil.createUser(username2)
		def request2Body = createPwResetBody(username2, 'newPass22345')

		assert EntryStoreClient.postRequest('/auth/pwreset', request1Body).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def user1Token = extractConfirmationToken(greenMail)
		assert EntryStoreClient.postRequest('/auth/pwreset', request2Body).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 2)
		def user2Token = extractConfirmationToken(greenMail, 1)
		assert confirmPasswordReset(user1Token).getResponseCode() == HTTP_OK

		when:
		def user2ConfirmConn = confirmPasswordReset(user2Token)

		then:
		user2ConfirmConn.getResponseCode() == HTTP_OK
		user2ConfirmConn.getContentType().contains('text/html')
		user2ConfirmConn.inputStream.text.contains('Password reset was successful.')
	}

	def "POST /auth/pwreset/confirm should confirm password reset and redirect to provided permitted url"() {
		given:
		def username = 'userResetSuccessUrlPermitted@test.com'
		UserUtil.createUser(username)
		def urlSuccess = EntryStoreClient.origin + '/123'
		def requestBody = JsonOutput.toJson([
			email             : username,
			password          : newPassword,
			urlsuccess        : urlSuccess,
			grecaptcharesponse: grecaptcharesponse
		])
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_SEE_OTHER
		confirmConn.getHeaderField('Location') == urlSuccess
	}

	def "POST /auth/pwreset/confirm should confirm password reset and not redirect to provided not permitted url"() {
		given:
		def username = 'userResetSuccessUrlNotPermitted@test.com'
		UserUtil.createUser(username)
		def urlSuccess = "https://example.org/store/blabla/999"
		def requestBody = JsonOutput.toJson([
			email             : username,
			password          : newPassword,
			urlsuccess        : urlSuccess,
			grecaptcharesponse: grecaptcharesponse
		])
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_OK
		confirmConn.getHeaderField('Location') == null
	}

	def "POST /auth/pwreset/confirm should not confirm password reset for a non-existing user and redirect to failure url"() {
		given:
		def username = 'userResetNotExistingFailureUrl@test.com'
		def user = UserUtil.createUser(username)
		def entryId = user['entryId']
		def urlfailure = EntryStoreClient.origin + '/123'
		def requestBody = JsonOutput.toJson([
			email             : 'userResetNotExistingFailureUrl@test.com',
			password          : newPassword,
			urlfailure        : urlfailure,
			grecaptcharesponse: grecaptcharesponse
		])
		assert EntryStoreClient.postRequest('/auth/pwreset', requestBody).getResponseCode() == HTTP_OK
		assert greenMail.waitForIncomingEmail(5000, 1)
		def token = extractConfirmationToken(greenMail)

		assert EntryStoreClient.deleteRequest('/_principals/entry/' + entryId).getResponseCode() == HTTP_NO_CONTENT
		assert EntryStoreClient.getRequest('/_principals/entry/' + entryId).getResponseCode() == HTTP_NOT_FOUND

		when:
		def confirmConn = confirmPasswordReset(token)

		then:
		confirmConn.getResponseCode() == HTTP_SEE_OTHER
		confirmConn.getHeaderField('Location') == urlfailure
	}

	def "POST /auth/pwreset should escape HTML in error messages to prevent injection"() {
		given:
		def maliciousEmail = '<script>alert(1)</script>'
		def requestBody = createPwResetBody(maliciousEmail)

		when:
		def conn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		conn.getResponseCode() == HTTP_BAD_REQUEST
		conn.getContentType().contains('text/html')
		def body = conn.errorStream.text
		!body.contains('<script>alert(1)</script>')
		body.contains('&lt;script&gt;alert(1)&lt;/script&gt;')
	}

	def "POST /auth/pwreset responds with generic 200 even when SMTP delivery fails"() {
		given:
		// Pins the SMTP-failure → generic 200 contract: a future regression that re-throws or
		// changes the response status on send failure would re-open the body-based enumeration leak
		// (the existing user would see an error body where a nonexistent user gets the generic
		// success body). Stopping greenMail forces the async dispatch to fail with connection-refused.
		def username = 'userResetSmtpFailure@test.com'
		UserUtil.createUser(username)
		greenMail.stop()

		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_OK
		resetPasswordConn.getContentType().contains('text/html')
		resetPasswordConn.inputStream.text.contains('A confirmation message was sent to ' + username.toLowerCase() + ', if the user exists.')

		cleanup:
		// greenMail.stop() closes the listening socket so the async dispatch's connect attempt fails
		// fast with ECONNREFUSED — Email.sendMessage's 3 internal retries against a closed port
		// complete in milliseconds, not seconds. Two seconds is therefore well above the worst-case
		// drain time on CI runners while still keeping the test snappy.
		Thread.sleep(2_000)
		greenMail.start()
		// Belt-and-braces: confirm no delayed delivery raced the restart. If this fires we'd otherwise
		// see the previous-test's message pollute the next test's mailbox. The probe gives the queue
		// 200ms post-restart to receive any in-flight delivery before asserting nothing arrived.
		assert !greenMail.waitForIncomingEmail(200, 1)
		assert greenMail.getReceivedMessages().size() == 0
	}

	def "POST /auth/pwreset disabled and nonexistent responses have identical shape"() {
		given:
		// Pins the normalization invariant: disabled and nonexistent users must produce structurally
		// identical responses so the body cannot be used to enumerate account state.
		def disabledEmail = 'userResetEqualityDisabled@test.com'
		def disabledUser = UserUtil.createUser(disabledEmail)
		def disabledUri = disabledUser['resourceUri'].toString()
		assert EntryStoreClient.putRequest(disabledUri, JsonOutput.toJson([disabled: 'true'])).getResponseCode() == HTTP_NO_CONTENT

		def nonexistentEmail = 'userResetEqualityNonexistent@test.com'

		def disabledBody = createPwResetBody(disabledEmail)
		def nonexistentBody = createPwResetBody(nonexistentEmail)

		when:
		def disabledConn = EntryStoreClient.postRequest('/auth/pwreset', disabledBody)
		def nonexistentConn = EntryStoreClient.postRequest('/auth/pwreset', nonexistentBody)

		then:
		disabledConn.getResponseCode() == nonexistentConn.getResponseCode()
		disabledConn.getContentType() == nonexistentConn.getContentType()
		// Replace each submitted email with a placeholder so the comparison ignores the only
		// substitution point and asserts the rest of the body is byte-identical.
		def disabledBodyText = disabledConn.inputStream.text.replace(disabledEmail.toLowerCase(), '<EMAIL>')
		def nonexistentBodyText = nonexistentConn.inputStream.text.replace(nonexistentEmail.toLowerCase(), '<EMAIL>')
		disabledBodyText == nonexistentBodyText
		!greenMail.waitForIncomingEmail(500, 1)
	}

	def "POST /auth/pwreset should return 503 when the reCaptcha verifier returns an upstream 5xx"() {
		given:
		def failStub = registerRecaptchaFailStub(502)

		def username = 'userPwResetVerifierDown@test.com'
		UserUtil.createUser(username)
		def requestBody = createPwResetBody(username)

		when:
		def resetPasswordConn = EntryStoreClient.postRequest('/auth/pwreset', requestBody)

		then:
		resetPasswordConn.getResponseCode() == HTTP_UNAVAILABLE
		resetPasswordConn.getContentType().contains('application/json')
		def body = JSON_PARSER.parseText(resetPasswordConn.errorStream.text)
		body['status'] == HTTP_UNAVAILABLE
		body['error'].toLowerCase().contains('unavailable')
		greenMail.getReceivedMessages().size() == 0
		wireMockServer.verify(1, postRequestedFor(urlPathEqualTo('/recaptcha/api/siteverify')))

		cleanup:
		wireMockServer.removeStub(failStub)
	}
}
