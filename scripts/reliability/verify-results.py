"""Check the JUnit output, including conditions and measurements, without publishing XML."""
import argparse
import json
import math
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

WORKLOAD = "ServiceReliabilityTest.verifySyntheticWorkload"
REQUIRED = {
    "PersonalReminderStatusTest.allDevicesGoneNeedsRegistrationAndOnlyANewAddressCanReceiveThisScheduleOnce",
    "PersonalReminderStatusTest.voluntaryRevocationCanReactivateTheSameDeviceBeforeItsFirstAttempt",
    "PersonalReminderStatusTest.lateGoneForAnOlderClaimDoesNotRevokeOrResendToTheRefreshedSubscription",
    "PersonalReminderStatusTest.upcomingListKeepsItsOrderAndLimitWithoutHidingAnOlderDetail",
    "PersonalReminderStatusTest.acceptanceOnAnotherDeviceSurvivesRevocationAndExpiry",
    "PersonalReminderStatusTest.acceptanceForAnEarlierScheduleCannotHideLaterExpiration",
    "PersonalReminderStatusTest.registrationGuidanceAndDispatchShareTheSameHalfOpenWindow",
    "PersonalReminderStatusTest.noEvidenceOrADifferentDueTimeCannotTriggerGuidance",
    "PersonalReminderStatusTest.cancellationAndCompletionStopDeliveryEvenAfterRegistration",
    *(f"PersonalReminderStatusTest.mixedOutcome-{n}" for n in range(1, 6)),
    WORKLOAD,
    "AiPauseIntegrationTest.pausedInstanceKeepsReadsAndReplaysWhileOnlyTheResumedInstanceCanSend",
    "BoundaryPersistenceTest.b05b11b12b13RejectWithoutChangingTheRound",
    "BoundaryPersistenceTest.b16SelectedRecipientsMatchTheStoredDispatch",
    "BoundaryPersistenceTest.b24MultipartLimitPersistsOnlyAcceptedBytes",
    "AiReliabilityTest.acceptedGenerationWithLostResponseIsUnknownAndNeedsExplicitResume",
    "AiReliabilityTest.legacyOrReplacedLeaseCannotBeReplayedByNewWorker",
    "OidcSessionIntegrationTest.serializesPreparationRetriesAndRejectsAnAddQueuedBehindFinalization",
    "OidcSessionIntegrationTest.teamFilesWorkBeforeAnyMeetingAndStayInsideTheirTeam",
    "OidcSessionIntegrationTest.preparationFilesRespectAssignmentAndCompletionWithoutOpeningGeneralUploads",
    "OidcSessionIntegrationTest.preparationFileWritesRecheckTheCurrentMeetingAssigneeAndItem",
    "OidcSessionIntegrationTest.teamGoalFilesFollowTheCurrentOwnerAndRejectMixedScopes",
    "OidcSessionIntegrationTest.expiredPrivateFileVersionsStayGoneOnConditionalReadsAndUploadRetries",
    "OidcSessionIntegrationTest.expiredMeetingFilesLoseOnlyAutomaticLinksAndKeepEveryVersionUsedByAnotherMeeting",
    "RevokedFileCleanupTest.requiresThirtyFullDaysForEveryVersionEvenIfTheRootExpired",
    "RevokedFileCleanupTest.neverPurgesInconsistentMeetingOrigins",
    "RevokedFileCleanupTest.protectsDocumentSourcesAndFirstUseOfStandaloneTeamFilesUntilUnlinked",
    "RevokedFileCleanupTest.skipsEntireFamilyWhenRevisionLockedAndRetriesAfterRelease",
    "RevokedFileCleanupTest.rollsBackOriginalLinkAndAllVersionsOnError",
    "RevokedFileCleanupTest.protectedFilesDoNotUseUpTheBatch",
    "RevokedFileCleanupTest.schedulerRunsWithoutUserTrafficAndCanBeDisabled",
    "RevokedFileCleanupTest.fileTrashDeadlineIsExclusiveEvenWhenAnotherMeetingProtectsTheFile",
    "RevokedFileCleanupTest.fileTrashRestoreHoldsTheFamilyAcrossCleanupAndNeverRecreatesDeletedRows",
    "RevokedFileCleanupTest.fileTrashPartialWriteRollsBackAndCanBeRetried",
    "OidcSessionIntegrationTest.privateFileTrashRestoresEveryVersionAndRejectsOldConfirmations",
    "OidcSessionIntegrationTest.privateFileTrashPaginatesByFileAndRejectsInvalidScopes",
    "OidcSessionIntegrationTest.teamFileTrashRequiresCurrentMembershipAndManagementPermission",
    "OidcSessionIntegrationTest.meetingFileTrashRestoresOriginalAndLinkedVersionInTheirOwnMeetings",
    "OidcSessionIntegrationTest.taskFileTrashFiltersAssignmentsAndRechecksTheCurrentAssigneeOnRestore",
    "ArchiveDownloadIntegrationTest.fourSlowDownloadsReleaseConnectionsAndCleanUpAfterOneDisconnect",
    "OidcSessionIntegrationTest.b14AndB15FriendChatRejectsWhitespaceAndRetainsOnlyValidMessages",
    "AdmissionAndBoundaryTest.aRetryUsesTheSameDailyAllowanceAndRejectionsDoNotConsumeIt",
    "AdmissionAndBoundaryTest.independentInstancesShareCommittedUsageAndRejectConflictingAdmission",
    "ReleaseCompatibilityTest.freshInstallRejectsMissingRuntimeGrantsAndDisabledTrigger",
    "ReleaseCompatibilityTest.existingSessionAndPendingDeliverySurviveUpgradeOverlapAndWorkerRollback",
    "AdmissionAndBoundaryTest.b07TiedTimestampsAtPageBoundaries",
    "AdmissionAndBoundaryTest.plannerAndCalendarLimitsAndReplays",
    "AdmissionAndBoundaryTest.limitsNewWorkButKeepsReplaysOtherAccountsAndMediaAvailable",
    "AdmissionAndBoundaryTest.sharedFileAndAiBudgetsDoNotStoreRejectedPayloads",
    "MeetingBoundaryTest.b05VersionMustBeAPositiveInt",
    "MeetingBoundaryTest.b11PreparationLimit",
    "MeetingBoundaryTest.b12AndB13SummaryAndUniqueMaterials",
    "MeetingBoundaryTest.b24FileBoundaryIsInBytes",
    "NoticeBoundaryTest.b16UniqueRecipientsAreOnlyAllowedForSelectedAudience",
    "OidcSessionIntegrationTest.b10B17B23UseServerTimeAtTheExactExpiry",
    "OidcSessionIntegrationTest.b15B18AndB19CheckPagingCooldownAndReactions",
    "OidcSessionIntegrationTest.createsOneTeamPerAccountAndKeyAndLimitsReadsToActiveMemberships",
    "OidcSessionIntegrationTest.midnightDefaultSurvivesConcurrentSessionsAndScheduler",
    "OidcSessionIntegrationTest.serializesCompetingTransfersAfterAuditFailureAndRejectsRemovedTargets",
    "AiReliabilityTest.oneOrZeroCallsLeftDoNotStartAudioAndTomorrowResumesOnce",
    "AiReliabilityTest.originalAndStatusReadsAgreeWithoutShippingAudioOrLockingTheTeam",
    "AiReliabilityTest.leaseIsStrictlyOlderThanThreeMinutesAndOldAttemptCannotWrite",
    "AiReliabilityTest.attachedTextCannotChooseAResourceOrApplyADifferentTasksTime",
    "AiReliabilityTest.rosterChangesAndRejoiningInvalidatePendingRunningAndCompletedSpeech",
    "AiReliabilityTest.acrossMidnightRechecksNewBudgetAndResumesAtGeneration",
    "AiReliabilityTest.assetCountAndSizeBoundariesAreIndependent",
    "PushDispatcherTest.slowProviderCoalescesTicksButOtherQueuesCanFinish",
    "WebPushSenderTest.onlyDefiniteConnectionFailuresBeforeBodySubscriptionAreKnownUnsent",
    "ReminderWorkerIntegrationTest.personalConnectionFailureUsesTheExistingOneMinuteRetry",
    "ReminderWorkerIntegrationTest.roleConnection-1",
    "ReminderWorkerIntegrationTest.roleConnection-2",
    "ReminderWorkerIntegrationTest.interactionConnection-1",
    "ReminderWorkerIntegrationTest.interactionConnection-2",
    "ReminderWorkerIntegrationTest.interactionConnection-3",
    "ReminderWorkerIntegrationTest.interactionDispatchSeparatesExpiryDeviceAcceptanceAndMissingSamples",
}
JOURNEYS = dict(today=35, personalWrite=20, teamRead=15, chat=10, notifications=10,
                meetingWrite=5, files=2, ai=3)
GAUGES = ("seconds", "heapBytes", "gcMillis", "threads", "tempEntries", "poolActive", "poolWaiting",
          "lockWaiters", "aiQueued", "aiOldestSeconds", "pushPaused", "commits")
ROUTES = {"ai.create", "ai.status", "inbox", "inbox.read", "chat.read", "chat.write", "file.read",
          "file.upload", "meeting", "team", "task.create", "task.edit", "task.read", "today",
          "prep.capture", "prep.edit", "prep.leader"}


# Each ID owns at least one independently discoverable JUnit assertion. A green
# server case does not imply that the separate browser or device checks passed.
BOUNDARIES = {
    "B01 B02 B03 B04 B06 B08": "AdmissionAndBoundaryTest.plannerAndCalendarLimitsAndReplays",
    "B05 B11 B12 B13": "BoundaryPersistenceTest.b05b11b12b13RejectWithoutChangingTheRound",
    "B07": "AdmissionAndBoundaryTest.b07TiedTimestampsAtPageBoundaries",
    "B09 B14": "AdmissionAndBoundaryTest.limitsNewWorkButKeepsReplaysOtherAccountsAndMediaAvailable",
    "B10 B17 B23": "OidcSessionIntegrationTest.b10B17B23UseServerTimeAtTheExactExpiry",
    "B14 B15": "OidcSessionIntegrationTest.b14AndB15FriendChatRejectsWhitespaceAndRetainsOnlyValidMessages",
    "B15 B18 B19": "OidcSessionIntegrationTest.b15B18AndB19CheckPagingCooldownAndReactions",
    "B16": "BoundaryPersistenceTest.b16SelectedRecipientsMatchTheStoredDispatch",
    "B20 B21": "ReminderWorkerIntegrationTest.personalWindowIncludesDueTimeButExcludesTheExactExpiryAndBatchesAtTwenty",
    "B22": "ReminderWorkerIntegrationTest.reminderLeaseCanBeReclaimedOneMicrosecondAfterExpiry",
    "B24": "BoundaryPersistenceTest.b24MultipartLimitPersistsOnlyAcceptedBytes",
    "B25 B36": "AiEvidenceTest.unicodeBoundariesApplyToDirectMemoSpeechCorrectionAndUtf8Attachments",
    "B26": "AiEvidenceTest.mediaLengthIncludesPrefixAndEncoding",
    "B27 B28": "AiReliabilityTest.assetCountAndSizeBoundariesAreIndependent",
    "B29": "AiReliabilityTest.dailyLimitCountsTheLastTwoSingleTransfersAndNoMore",
    "B30": "AiReliabilityTest.leaseIsStrictlyOlderThanThreeMinutesAndOldAttemptCannotWrite",
    "B31 B33": "AiReliabilityTest.listingFiftyDoesNotShortenDetailRetentionAndExpiryIsExclusive",
    "B32": "AiEvidenceTest.thirtyProposalsMaximum",
    "B34": "ReminderWorkerIntegrationTest.interactionDispatchSeparatesExpiryDeviceAcceptanceAndMissingSamples",
    "B35": "ReminderWorkerIntegrationTest.unconfirmedFourthInteractionIsNeverAutomaticallyReplayed",
}
BY_CASE = {case: ids.split() for ids, case in BOUNDARIES.items()}
BY_CASE["ReminderWorkerIntegrationTest.claimsOnceAcrossWorkersAndFencesTheOldTokenAfterTheLeaseExpires"] = ["B22"]
BY_CASE["ReminderWorkerIntegrationTest.explicitRetriesStopAfterFourAndExpiredLegacyClaimsStayUnconfirmed"] = ["B35"]
CLOCK = "ClockBoundaryIntegrationTest."
for skew in (-2, 0, 2):
    day = "2028-02-28" if skew < 0 else "2028-02-29"
    BY_CASE[CLOCK + f'date skew="{skew}" day="{day}"'] = ["B04"]
    for reverse in ("false", "true"):
        for action, group in (("lease", "B30"), ("reminder", "B20")):
            BY_CASE[CLOCK + f'{action} skew="{skew}" reverse="{reverse}"'] = [group]
MEDIA = "AiMediaBoundaryIntegrationTest."
for field, size, limit in (("audio", 5999982, 8000000), ("image", 4499982, 6000000), ("photo", 2999982, 4000000)):
    for delta, status in ((0, 202), (2 if field == "audio" else 1, 400)):
        name = f'B26 "{field}" bytes="{size+delta}" URL="{limit+(2 if delta else -2)}" HTTP="{status}"'
        BY_CASE[MEDIA + name] = ["B26"]
for count, duplicate, status in ((11, "false", 202), (12, "false", 202), (13, "false", 400), (2, "true", 400)):
    BY_CASE[MEDIA + f'B27 count="{count}" duplicate="{duplicate}" HTTP="{status}"'] = ["B27"]
for size in (10485759, 10485760, 10485761):
    BY_CASE[MEDIA + f'B28 bytes="{size}" HTTP="{413 if size > 10485760 else 202}"'] = ["B28"]
REQUIRED.update(BY_CASE)


def boundary_report(passed, failed, skipped, duplicates):
    report = {}
    for case, ids in BY_CASE.items():
        for name in ids:
            if case in failed:
                report[name] = "실패"
            elif case in skipped or case in duplicates or not passed[case]:
                if report.get(name) != "실패":
                    report[name] = "미실행"
            else:
                report.setdefault(name, "통과")
    return report


def nonnegative(value):
    return type(value) in (int, float) and math.isfinite(value) and value >= 0


def complete_measurements(run, samples):
    if not samples or any(sample.get("phase") != run["phase"] or
                          not all(nonnegative(sample.get(key)) for key in GAUGES) for sample in samples):
        return False
    http = run["http"]
    counts = Counter()
    for name, value in http["responses"].items():
        route, _, code = name.rpartition("/")
        if not re.fullmatch(r"[a-zA-Z.]+", route) or not re.fullmatch(r"2\d\d", code):
            return False
        if type(value) is not int or value < 1:
            return False
        counts[route] += value
    if set(counts) != set(http["bytes"]) or not all(nonnegative(v) for v in http["bytes"].values()):
        return False
    for name, value in list(counts.items()):
        if name.endswith((".hot", ".other")) or name in ("today.large", "today.medium", "today.ordinary"):
            counts[name.rsplit(".", 1)[0]] += value
    timings = http["milliseconds"]
    if not ROUTES.issubset(counts) or set(counts) != set(timings):
        return False
    for name, count in counts.items():
        data = timings[name]
        percentiles = [data.get(key) for key in ("p50", "p95", "p99")]
        if (data.get("n") != count or not all(nonnegative(p) for p in percentiles)
                or percentiles != sorted(percentiles)):
            return False
    return counts["today"] == 35 and counts["ai.create"] == 3


def verify(folder, mode):
    expected = REQUIRED if mode == "small" else {WORKLOAD}
    passed, skipped, failed = Counter(), set(), set()
    lines = []
    observers = Counter()
    for file in sorted(folder.glob("TEST-*.xml")):
        root = ET.parse(file).getroot()
        for test in root.findall("testcase"):
            name = test.attrib["classname"].split(".")[-1] + "." + test.attrib["name"].split("(")[0]
            if test.find("failure") is not None or test.find("error") is not None:
                failed.add(name)
            elif test.find("skipped") is not None:
                skipped.add(name)
            else:
                passed[name] += 1
        if root.get("name", "").endswith(".ServiceReliabilityTest"):
            lines.extend(root.findtext("system-out", "").splitlines())
        for line in root.findtext("system-out", "").splitlines():
            match = re.fullmatch(r"OBSERVER pool=4 observer=1 waiting=([123]) closed=true", line)
            if match:
                observers[match[1]] += 1
    missing = expected.difference(passed)
    duplicates = {name for name in expected if passed[name] > 1}
    report = {"mode": mode, "commit": os.getenv("GITHUB_SHA", "local"),
              "required": len(expected), "passed": sum(passed.values()), "skipped": len(skipped),
              "failed": len(failed), "missing": sorted(missing), "duplicates": sorted(duplicates)}
    report["seed"] = 20261221
    if mode == "small":
        report["boundaryGroups"] = boundary_report(passed, failed, skipped, duplicates)
    if missing or duplicates or failed or skipped.intersection(expected):
        return "실패" if failed else "미실행", report
    header = [line for line in lines if line.startswith("COHORT ")]
    if len(header) != 1 or not re.fullmatch(
            rf"COHORT seed=20261221 mode={mode} days={7 if mode == 'small' else 90} "
            r"fingerprint=[a-f0-9]{32} smallRollback=[a-f0-9]{32}", header[0]):
        return "미실행", report
    report["fixture"] = header[0]
    if mode == "small":
        report["closedObserversByWaiterCount"] = dict(observers)
        if observers != Counter({"1": 2, "2": 2, "3": 1}):
            return "미실행", report
        if header[0].split("fingerprint=")[1][:32] != header[0][-32:]:
            return "실패", report
    else:
        rows = [json.loads(line[7:]) for line in lines if line.startswith("RESULT ")]
        samples = [json.loads(line[7:]) for line in lines if line.startswith("SAMPLE ")]
        if len(rows) != 1 or not samples:
            return "미실행", report
        run = rows[0]
        report["counts"] = {key: run[key] for key in ("planned", "started", "completed", "dropped", "lateOver100ms")}
        if (run["phase"] != mode or run["stop"] != "none" or run["journeys"] != JOURNEYS
                or any(run[key] != 100 for key in ("planned", "started", "completed"))
                or run["unfinished"] or run["unstarted"] or run["dropped"]):
            return "실패", report
        if not complete_measurements(run, samples):
            return "미실행", report
        report["samples"] = [{key: sample[key] for key in GAUGES} for sample in samples]
        for metric in ("responses", "milliseconds", "bytes"):
            report[metric] = run["http"][metric]
    return "통과", report


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--mode", choices=("small", "sanity"), default="small")
    args = parser.parse_args()
    try:
        status, report = verify(args.directory, args.mode)
    except (ET.ParseError, ValueError, TypeError, KeyError, OSError) as error:
        status, report = "미실행", {"error": type(error).__name__}
    # Keep the sanitized report in job history. Never upload the full Spring log or JUnit XML.
    text = json.dumps({"status": status, **report}, ensure_ascii=False, sort_keys=True)
    print(text)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write("    " + text + "\n")
    return {"통과": 0, "실패": 1, "미실행": 2}[status]


if __name__ == "__main__":
    sys.exit(main())
