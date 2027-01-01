#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>
#include <vector>

#include "ConnectionsManager.h"
#include "Request.h"

struct ConnectionsManagerGuidTestAccess {
    static std::map<int32_t, std::vector<int32_t>> &requestsByGuids(ConnectionsManager &cm) {
        return cm.requestsByGuids;
    }
    static std::map<int32_t, int32_t> &guidsByRequests(ConnectionsManager &cm) {
        return cm.guidsByRequests;
    }
    static requestsList &requestsQueue(ConnectionsManager &cm) {
        return cm.requestsQueue;
    }
    static requestsList &waitingLoginRequests(ConnectionsManager &cm) {
        return cm.waitingLoginRequests;
    }
    static requestsList &runningRequests(ConnectionsManager &cm) {
        return cm.runningRequests;
    }
    static void checkPendingTasks(ConnectionsManager &cm) {
        cm.checkPendingTasks();
    }
    static void removeRequestFromGuid(ConnectionsManager &cm, int32_t requestToken) {
        cm.removeRequestFromGuid(requestToken);
    }
};

namespace {

int gFailures = 0;

#define CHECK_EQ(actual, expected)                                                                 \
    do {                                                                                           \
        auto _a = (actual);                                                                        \
        auto _e = (expected);                                                                      \
        if (_a != _e) {                                                                            \
            std::cerr << "[FAIL] " << __FUNCTION__ << ":" << __LINE__ << " expected " << _e       \
                      << " got " << _a << "\n";                                                    \
            ++gFailures;                                                                           \
        }                                                                                          \
    } while (0)

#define CHECK_TRUE(cond)                                                                           \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            std::cerr << "[FAIL] " << __FUNCTION__ << ":" << __LINE__ << " condition failed: "    \
                      << #cond << "\n";                                                            \
            ++gFailures;                                                                           \
        }                                                                                          \
    } while (0)

void bindSync(ConnectionsManager &cm, int32_t token, int32_t guid) {
    cm.bindRequestToGuid(token, guid);
    ConnectionsManagerGuidTestAccess::checkPendingTasks(cm);
}

void cancelGuidSync(ConnectionsManager &cm, int32_t guid) {
    cm.cancelRequestsForGuid(guid);
    ConnectionsManagerGuidTestAccess::checkPendingTasks(cm);
}

std::unique_ptr<Request> makeDummyRequest(int32_t token) {
    auto req = std::make_unique<Request>(
        0, token, ConnectionTypeGeneric, 0, 1, nullptr, nullptr, nullptr, nullptr);
    req->rawRequest = nullptr;
    return req;
}

void testSingleTokenRemovalAndBucketPruning() {
    ConnectionsManager cm(0);
    constexpr int32_t kGuid = 10;
    constexpr int32_t kToken = 50000001;

    bindSync(cm, kToken, kGuid);
    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);

    CHECK_EQ(byGuid.size(), static_cast<size_t>(1));
    CHECK_EQ(byGuid[kGuid].size(), static_cast<size_t>(1));
    CHECK_EQ(byGuid[kGuid][0], kToken);
    CHECK_EQ(byReq.size(), static_cast<size_t>(1));
    CHECK_EQ(byReq[kToken], kGuid);

    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kToken);

    CHECK_TRUE(byGuid.find(kGuid) == byGuid.end());
    CHECK_EQ(byGuid.size(), static_cast<size_t>(0));
    CHECK_TRUE(byReq.find(kToken) == byReq.end());
    CHECK_EQ(byReq.size(), static_cast<size_t>(0));
}

void testSiblingTokenRetentionAndCancel() {
    ConnectionsManager cm(0);
    constexpr int32_t kGuid = 20;
    constexpr int32_t kToken1 = 50000010;
    constexpr int32_t kToken2 = 50000011;
    constexpr int32_t kUnrelatedToken = 50000099;

    auto &queue = ConnectionsManagerGuidTestAccess::requestsQueue(cm);
    queue.push_back(makeDummyRequest(kToken2));
    queue.push_back(makeDummyRequest(kUnrelatedToken));

    bindSync(cm, kToken1, kGuid);
    bindSync(cm, kToken2, kGuid);

    // Complete/remove kToken1; kToken2 must remain in requestsByGuids[kGuid].
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kToken1);

    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);

    CHECK_TRUE(byGuid.find(kGuid) != byGuid.end());
    CHECK_EQ(byGuid[kGuid].size(), static_cast<size_t>(1));
    CHECK_EQ(byGuid[kGuid][0], kToken2);
    CHECK_TRUE(byReq.find(kToken1) == byReq.end());
    CHECK_EQ(byReq[kToken2], kGuid);

    // Cancelling kGuid should cancel kToken2 and leave kUnrelatedToken intact.
    cancelGuidSync(cm, kGuid);

    CHECK_TRUE(byGuid.find(kGuid) == byGuid.end());
    CHECK_EQ(byReq.size(), static_cast<size_t>(0));
    CHECK_EQ(queue.size(), static_cast<size_t>(1));
    CHECK_EQ(queue.front()->requestToken, kUnrelatedToken);
}

void testUnboundAndAlreadyRemovedTokenNoOp() {
    ConnectionsManager cm(0);
    constexpr int32_t kGuid = 30;
    constexpr int32_t kBoundToken = 50000020;
    constexpr int32_t kUnboundToken = 50000021;

    bindSync(cm, kBoundToken, kGuid);

    // Removing an unbound token must not disturb existing entries.
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kUnboundToken);

    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);
    CHECK_EQ(byGuid.size(), static_cast<size_t>(1));
    CHECK_EQ(byGuid[kGuid].size(), static_cast<size_t>(1));
    CHECK_EQ(byReq.size(), static_cast<size_t>(1));

    // Removing kBoundToken twice: first removes it, second is a safe no-op.
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kBoundToken);
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kBoundToken);

    CHECK_EQ(byGuid.size(), static_cast<size_t>(0));
    CHECK_EQ(byReq.size(), static_cast<size_t>(0));
}

void testDuplicateTokenRemoval() {
    ConnectionsManager cm(0);
    constexpr int32_t kGuid = 40;
    constexpr int32_t kDupToken = 50000030;
    constexpr int32_t kSiblingToken = 50000031;

    // Bind the same token twice to one GUID alongside a sibling.
    bindSync(cm, kDupToken, kGuid);
    bindSync(cm, kSiblingToken, kGuid);
    bindSync(cm, kDupToken, kGuid);

    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);
    CHECK_EQ(byGuid[kGuid].size(), static_cast<size_t>(3));

    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kDupToken);
    CHECK_TRUE(byGuid.find(kGuid) != byGuid.end());
    CHECK_EQ(byGuid[kGuid].size(), static_cast<size_t>(1));
    CHECK_EQ(byGuid[kGuid][0], kSiblingToken);
    CHECK_TRUE(byReq.find(kDupToken) == byReq.end());
    CHECK_EQ(byReq[kSiblingToken], kGuid);

    // Removing the last sibling prunes the empty GUID bucket.
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kSiblingToken);
    CHECK_TRUE(byGuid.find(kGuid) == byGuid.end());
    CHECK_EQ(byReq.size(), static_cast<size_t>(0));
}

void testTokenEqualsGuidCoincidence() {
    ConnectionsManager cm(0);
    constexpr int32_t kValue = 42;

    bindSync(cm, kValue, kValue);
    ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, kValue);

    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);
    CHECK_EQ(byGuid.size(), static_cast<size_t>(0));
    CHECK_EQ(byReq.size(), static_cast<size_t>(0));
}

void runBenchmark(bool assertZeroRetained) {
    ConnectionsManager cm(0);
    constexpr int32_t kGuid = 1;
    constexpr int32_t kCompletedCount = 10000;
    constexpr int32_t kActiveCount = 50;
    constexpr int32_t kCompletedBaseToken = 50000001;
    constexpr int32_t kActiveBaseToken = 60000001;

    for (int32_t i = 0; i < kCompletedCount; ++i) {
        int32_t token = kCompletedBaseToken + i;
        bindSync(cm, token, kGuid);
        ConnectionsManagerGuidTestAccess::removeRequestFromGuid(cm, token);
    }

    auto &queue = ConnectionsManagerGuidTestAccess::requestsQueue(cm);
    for (int32_t i = 0; i < kActiveCount; ++i) {
        queue.push_back(makeDummyRequest(kActiveBaseToken + i));
    }

    auto &byGuid = ConnectionsManagerGuidTestAccess::requestsByGuids(cm);
    auto &byReq = ConnectionsManagerGuidTestAccess::guidsByRequests(cm);
    size_t retainedTokens = 0;
    auto it = byGuid.find(kGuid);
    if (it != byGuid.end()) {
        retainedTokens = it->second.size();
    }
    size_t expectedStaleComparisons = retainedTokens * queue.size();

    auto start = std::chrono::steady_clock::now();
    cancelGuidSync(cm, kGuid);
    auto end = std::chrono::steady_clock::now();
    double elapsedUs = std::chrono::duration<double, std::micro>(end - start).count();

    std::cout << "[BENCHMARK] R=" << kCompletedCount
              << " active=" << kActiveCount
              << " retained_tokens=" << retainedTokens
              << " stale_list_comparisons=" << expectedStaleComparisons
              << " cancelRequestsForGuid_us=" << elapsedUs
              << " remaining_active=" << queue.size()
              << " remaining_guidsByRequests=" << byReq.size()
              << "\n";

    CHECK_EQ(queue.size(), static_cast<size_t>(kActiveCount));
    if (assertZeroRetained) {
        CHECK_EQ(retainedTokens, static_cast<size_t>(0));
        CHECK_EQ(expectedStaleComparisons, static_cast<size_t>(0));
        CHECK_EQ(byGuid.size(), static_cast<size_t>(0));
        CHECK_EQ(byReq.size(), static_cast<size_t>(0));
    }
}

}  // namespace

int main(int argc, char **argv) {
    bool benchmarkOnly = (argc > 1 && std::strcmp(argv[1], "--benchmark-only") == 0);
    if (benchmarkOnly) {
        runBenchmark(false);
        return 0;
    }

    testSingleTokenRemovalAndBucketPruning();
    testSiblingTokenRetentionAndCancel();
    testUnboundAndAlreadyRemovedTokenNoOp();
    testDuplicateTokenRemoval();
    testTokenEqualsGuidCoincidence();
    runBenchmark(true);

    if (gFailures == 0) {
        std::cout << "ALL TESTS PASSED\n";
        return 0;
    }
    std::cerr << gFailures << " FAILURE(S)\n";
    return 1;
}
