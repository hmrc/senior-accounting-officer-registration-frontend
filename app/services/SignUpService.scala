/*
 * Copyright 2026 HM Revenue & Customs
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

package services

import connectors.SignUpConnector
import models.UserAnswers
import models.registration.*
import pages.*
import play.api.i18n.Lang.logger
import play.api.libs.json.Json
import repositories.SessionRepository
import services.SignUpService.*
import services.SignUpService.SignUpResult.*
import uk.gov.hmrc.http.*

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import scala.util.control.NonFatal

import java.util.UUID
import javax.inject.Inject
import play.api.i18n.Messages

import SignUpService.*

class SignUpService @Inject() (
    signupConnector: SignUpConnector,
    contactService: ContactCheckYourAnswersService,
    repository: SessionRepository
)(using ExecutionContext) {

  def submit(userAnswers: UserAnswers)(using HeaderCarrier, Messages): Future[SignUpResult] =
    mapRequest(userAnswers, idempotencyKey = None)
      .fold(Future.successful(InsufficientUserAnswers))(callSignUp)

  def submitWithFaultTolerance(userAnswers: UserAnswers)(using HeaderCarrier, Messages): Future[SignUpResult] = {
    getIdempotencyKey(userAnswers).flatMap { idempotencyKey =>
      mapRequest(userAnswers, Some(idempotencyKey))
        .fold(Future.successful(InsufficientUserAnswers))(callSignUpWithFaultTolerance)
    }
  }

  def getRegistrationState(idempotencyKey: String, userId: String)(using HeaderCarrier): Future[SignUpResult] =
    callGetRegistrationState(idempotencyKey, userId)

  private def mapRequest(userAnswers: UserAnswers, idempotencyKey: Option[String])(using messages: Messages): Option[SignUpRequest] =
    for {
      companyDetails <- userAnswers.get(CompanyDetailsPage)
      contacts       <- getContacts(userAnswers)
    } yield SignUpRequest(
      etmpSafeId = companyDetails.registeredBusinessPartnerId,
      nominatedCompany = NominatedCompany(
        name = companyDetails.companyName,
        crn = companyDetails.companyNumber,
        utr = companyDetails.ctUtr
      ),
      contacts = contacts,
      idempotencyKey = idempotencyKey,
      language = messages.toSignUpLanguage
    )

  private def getContacts(userAnswers: UserAnswers): Option[List[Contact]] = {
    val contacts = contactService
      .getContactsForCheckYourAnswers(userAnswers)
      .map(answers => answers.firstContact :: answers.secondContact.toList)
    contacts.map(_.map(info => Contact(name = info.name, email = info.email, status = "valid", language = "en-GB")))
  }

  private def callSignUp(request: SignUpRequest)(using HeaderCarrier): Future[SignUpResult] =
    signupConnector.submit(request).map {
      case HttpResponse(200, body, _) =>
        Try(Json.parse(body).as[SignUpResponse]).fold(
          {
            case NonFatal(_) => MalformedResponse
            case fatal       => throw fatal
          },
          response => SignUpResult.Success(response.subscriptionId)
        )
      case HttpResponse(400, _, _)                  => BadRequestFailure
      case HttpResponse(status @ (500 | 502), _, _) => ProtectedServiceFailure(status)
      case HttpResponse(422, _, _)                  => AlreadyRegistered
      case HttpResponse(status, _, _)               => UnknownFailure(status)
    }

  private def callSignUpWithFaultTolerance(request: SignUpRequest)(using HeaderCarrier): Future[SignUpResult] =
    signupConnector.submitWithFaultTolerance(request).map {
      case HttpResponse(202, body, _) =>
        Try(Json.parse(body).as[SignUpFaultToleranceResponse]).fold(
          {
            case NonFatal(_) => MalformedResponse
            case fatal       => throw fatal
          },
          response => SignUpResult.Pending(response.idempotencyKey)
        )
      case HttpResponse(400, _, _)                  => BadRequestFailure
      case HttpResponse(status @ (500 | 502), _, _) => ProtectedServiceFailure(status)
      case HttpResponse(422, _, _)                  => AlreadyRegistered
      case HttpResponse(status, _, _)               => UnknownFailure(status)
    }

  private def callGetRegistrationState(idempotencyKey: String, userId: String)(using
      HeaderCarrier
  ): Future[SignUpResult] =
    signupConnector.getStateOfWorkItem(idempotencyKey).map {
      case HttpResponse(200, body, _) =>
        Try(Json.parse(body).as[SignUpResponse]).fold(
          {
            case NonFatal(_) => MalformedResponse
            case fatal       => throw fatal
          },
          response =>
            repository
              .clear(userId)
              .recover { case NonFatal(e) =>
                logger.warn("[callGetRegistrationState][CLEAR_MONGO_FAIL]", e)
                false
              }
            SignUpResult.Success(response.subscriptionId)
        )
      case HttpResponse(204, _, _)                  => SignUpResult.Pending(idempotencyKey)
      case HttpResponse(400, _, _)                  => BadRequestFailure
      case HttpResponse(status @ (500 | 502), _, _) => ProtectedServiceFailure(status)
      case HttpResponse(422, _, _)                  => AlreadyRegistered
      case HttpResponse(status, _, _)               => UnknownFailure(status)
    }

  private def getIdempotencyKey(userAnswers: UserAnswers): Future[String] =
    userAnswers
      .getNullable(IdempotencyKey)
      .fold {
        val newKey = UUID.randomUUID().toString
        for {
          updatedAnswers <- Future.fromTry(
            userAnswers.set(IdempotencyKey, Some(newKey))
          )
          _ <- repository.set(updatedAnswers)
        } yield newKey
      }(Future.successful)
}

object SignUpService {

  sealed trait Failure

  enum SignUpResult {
    case Success(subscriptionId: String)      extends SignUpResult
    case Pending(idempotencyKey: String)      extends SignUpResult
    case InsufficientUserAnswers              extends SignUpResult with Failure
    case MalformedResponse                    extends SignUpResult with Failure
    case BadRequestFailure                    extends SignUpResult with Failure
    case AlreadyRegistered                    extends SignUpResult with Failure
    case ProtectedServiceFailure(status: Int) extends SignUpResult with Failure
    case UnknownFailure(status: Int)          extends SignUpResult with Failure
  }

  extension (messages: Messages) {
    def toSignUpLanguage: SignUpLanguage = {
      if messages.lang.code == "cy" then SignUpLanguage.Welsh else SignUpLanguage.English
    }
  }
}



