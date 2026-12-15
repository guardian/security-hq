package com.gu.guardianduty

import com.gu.anghammarad.models.*
import io.circe.parser.*

import java.time.LocalDate
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

object GuardianDuty {

  /** Severity threshold — only notify for HIGH (7.0–8.9) and CRITICAL (9.0–10.0).
    */
  private val minimumSeverity: Double = 7.0
  private val criticalSeverity: Double = 9.0

  private def notificationTargets(finding: GuardDutyFinding) = List(
    GithubTeamSlug("devx-security"),
    GithubTeamSlug("infosec"),
    AwsAccount(finding.accountId)
  )

  /** Core processing function. Parses the raw EventBridge JSON, filters by severity, and sends a notification via the
    * provided notification service.
    *
    * @param rawJson
    *   the full EventBridge event JSON string
    * @param services
    *   application dependencies (logger, notifications, etc.)
    * @return
    *   Unit (side-effecting)
    */
  def processEvent(
      rawJson: String,
      services: Services,
      today: LocalDate,
      runbookUrl: String
  )(using ExecutionContext): Unit = {
    services.logger.log("Processing GuardDuty finding")
    val finding = decode[GuardDutyEventBridgeEvent](rawJson) match {
      case Left(err) =>
        services.logger.log(s"Failed to parse event JSON: ${err.getMessage}")
        throw err
      case Right(event) => event.detail
    }
    services.logger.log(
      s"Finding: severity=${finding.severity}, type=${finding.`type`}, title=${finding.title}"
    )

    if (finding.severity >= minimumSeverity) {
      val standardNotifications =
        notificationTargets(finding).map(target => findingAsNotification(finding, target, today, runbookUrl))
      val centralProdNotification =
        if (finding.severity >= criticalSeverity) Some(findingAsCentralProdNotification(finding, runbookUrl)) else None

      val notifications = standardNotifications ++ centralProdNotification

      val notificationSends = Future.sequence(notifications.map(services.notifications.notify))
      val notificationIds = Await.result(notificationSends, 30.seconds)
      services.logger.log(s"Notifications sent: $notificationIds")
    } else {
      services.logger.log(
        s"Finding ${finding.title} with severity ${finding.severity} below threshold $minimumSeverity, skipping notification."
      )
    }
  }

  private def calculateSeverityLabel(severity: Double): String = {
    if (severity >= 9.0) "CRITICAL"
    else if (severity >= 7.0) "HIGH"
    else if (severity >= 4.0) "MEDIUM"
    else "LOW"
  }

  private def buildFindingMessage(finding: GuardDutyFinding, severityLabel: String): String = {
    val optionalTitle = {
      // for some finding types the title and description are identical
      if (finding.title != finding.description) s"${finding.title}\n\n"
      else ""
    }
    val message =
      s"""${optionalTitle}AWS account: `${finding.accountId}`
         |Region: `${finding.region}`
         |Severity: ${finding.severity} [$severityLabel]
         |
         |${finding.description}""".stripMargin

    message
  }

  private def actions(finding: GuardDutyFinding, runbookUrl: String): List[Action] =
    List(
      Action("View in GuardDuty console", finding.consoleUrl),
      Action("Open runbook", runbookUrl)
    )

  private def findingAsNotification(
      finding: GuardDutyFinding,
      target: Target,
      today: LocalDate,
      runbookUrl: String
  ): Notification = {
    val severityLabel = calculateSeverityLabel(finding.severity)
    val rawSubject = s"[$severityLabel] GuardDuty: ${finding.`type`}"
    val subject =
      // SNS enforces a 100-character limit on the Subject field
      if (rawSubject.length > 100) rawSubject.take(97) + "..."
      else rawSubject

    Notification(
      subject = subject,
      message = buildFindingMessage(finding, severityLabel),
      actions = actions(finding, runbookUrl),
      target = List(target),
      channel = Preferred(HangoutsChat),
      sourceSystem = "guardian-duty",
      // Include date string in thread key to make updates on following days
      // appear in new threads, avoiding them remaining lost and unseen in old
      // messages
      threadKey = Some(s"${finding.id}-$today")
    )
  }

  private def findingAsCentralProdNotification(
      finding: GuardDutyFinding,
      runbookUrl: String
  ): Notification = {
    val severityLabel = calculateSeverityLabel(finding.severity)
    val rawSubject = s"Central production: please action urgently - GuardDuty alert: ${finding.`type`}"
    val subject =
      // SNS enforces a 100-character limit on the Subject field
      if (rawSubject.length > 100) rawSubject.take(97) + "..."
      else rawSubject

    val message =
      s"""Dear Central Production,
         |
         |A critical severity security incident has been detected by AWS GuardDuty. A notification has also been
         |sent to the team which owns this service, but if Central Production is receiving this outside of usual
         |developer working hours (Monday to Friday 9am-6pm GMT) then please escalate this by calling the usual
         |24/7 contacts ASAP. Let them know that we've received a critical AWS GuardDuty alert which is to be
         |investigated immediately. Please also forward them this notification email.
         |
         |Thank you!
         |
         |DevX Security
         |
         |---
         |
         |${buildFindingMessage(finding, severityLabel)}
         |""".stripMargin

    Notification(
      subject = subject,
      message = message,
      actions = actions(finding, runbookUrl),
      target = List(GithubTeamSlug("central-production")),
      channel = Preferred(Email),
      sourceSystem = "guardian-duty"
    )
  }
}
