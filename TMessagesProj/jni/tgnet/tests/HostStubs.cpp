// Minimal host-only stubs for unrelated tgnet components referenced by
// ConnectionsManager.cpp outside the GUID binding/removal/cancellation path.

#include <cstdint>
#include <memory>
#include <vector>

#include "ConnectionsManager.h"
#include "Datacenter.h"
#include "Handshake.h"
#include "MTProtoScheme.h"
#include "NativeByteBuffer.h"

extern "C" void AES_ctr128_encrypt(const unsigned char *, unsigned char *, size_t,
                                   const void *, unsigned char[16], unsigned char[16],
                                   unsigned int *) {}

void ConnectionsManager::engineCancelRequest(Request *) {}
void ConnectionsManager::engineCheckProxy(ProxyCheckInfo *) {}
void ConnectionsManager::engineDestroyMainSessions() {}
void ConnectionsManager::engineMakeAuthKey(Datacenter *) {}
void ConnectionsManager::processRequestQueueEngine() {}

Datacenter::Datacenter(int32_t, uint32_t) {}
void Datacenter::beginHandshake(HandshakeType, bool) {}
void Datacenter::clearServerSalts(bool) {}
NativeByteBuffer *Datacenter::createRequestsData(std::vector<std::unique_ptr<NetworkMessage>> &, int32_t *, Connection *, bool) { return nullptr; }
void Datacenter::exportAuthorization() {}
Connection *Datacenter::getConnectionByType(uint32_t, bool, int32_t) { return nullptr; }
TcpAddress *Datacenter::getCurrentAddress(uint32_t) { return nullptr; }
int32_t Datacenter::getCurrentPort(uint32_t) { return 0; }
uint32_t Datacenter::getDatacenterId() { return 0; }
Connection *Datacenter::getGenericConnection(bool, int32_t) { return nullptr; }
Connection *Datacenter::getGenericMediaConnection(bool, int32_t) { return nullptr; }
Connection *Datacenter::getProxyConnection(uint8_t, bool, bool) { return nullptr; }
Connection *Datacenter::getPushConnection(bool) { return nullptr; }
void Datacenter::getSessions(std::vector<int64_t> &) {}
Connection *Datacenter::getTempConnection(bool) { return nullptr; }
bool Datacenter::hasAuthKey(ConnectionType, int32_t) { return false; }
bool Datacenter::hasMediaAddress() { return false; }
bool Datacenter::hasPermanentAuthKey() { return false; }
bool Datacenter::isExportingAuthorization() { return false; }
bool Datacenter::isHandshaking(bool) { return false; }
bool Datacenter::isHandshakingAny() { return false; }
void Datacenter::onHandshakeComplete(Handshake *, int64_t, ByteArray *, int32_t) {}
void Datacenter::onHandshakeConnectionClosed(Connection *) {}
void Datacenter::recreateSessions(HandshakeType) {}
void Datacenter::replaceAddresses(std::vector<TcpAddress> &, uint32_t) {}
void Datacenter::resetInitVersion() {}
void Datacenter::serializeToStream(NativeByteBuffer *) {}
