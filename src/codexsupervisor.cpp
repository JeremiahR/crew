#include "backend.h"

#include <QCborArray>
#include <utility>

namespace {
QCborMap problem(const QString &reason) { return {{"error", reason}}; }
}

void Backend::openCodexSupervisor(const QString &hostKey) {
    auto *host = hostByKey(hostKey);
    if (!host || !host->connected() || !host->supportsSupervisor()) {
        emit supervisorError(tr("Connect to this computer and update its running crewd first."));
        return;
    }
    host->request({{"t", "supervisor_open"}}, [this, host](const QCborMap &reply) {
        auto *session = host->session(reply.value("id").toString());
        if (!session) {
            emit supervisorError(reply.value("error").toString(tr("Could not open Codex Supervisor.")));
            return;
        }
        reviewInstruction(false);
        if (m_codexSupervisor && m_codexSupervisor->host() && m_codexSupervisor->host() != host)
            m_codexSupervisor->host()->send({{"t", "supervisor_detach"}});
        m_codexSupervisor = session;
        select(session);
        if (session->started() && !session->running())
            host->send({{"t", "restart"}, {"id", session->id()}});
    });
}

void Backend::reviewInstruction(bool accept) {
    if (!m_review)
        return;
    m_reviewTimeout.stop();
    auto resolve = std::exchange(m_review, {});
    emit reviewEnded();
    resolve(accept);
}

void Backend::handleSupervisor(Host *source, const QCborMap &message) {
    // A remote daemon cannot opt itself into reading other hosts. Only the
    // session opened by the person in this window may use this bridge.
    const auto origin = m_codexSupervisor;
    if (!origin || source != origin->host() || origin->id() != message.value("session").toString())
        return;
    if (!origin->running()) return;
    auto reply = [origin, r = message.value("r")](const QCborMap &result) {
        if (origin && origin->host())
            origin->host()->send({{"t", "supervisor_result"}, {"r", r}, {"result", result}});
    };
    const auto tool = message.value("tool").toString();
    const auto args = message.value("args").toMap();
    if (tool == "brief") {
        QCborArray agents, offline;
        for (auto *host : m_hosts)
            if (!host->connected())
                offline.append(host->name());
        for (auto *s : m_sessions) {
            if (s == origin)
                continue;
            auto info = fleetAgentInfo(s);
            if (s->kind() == "auth") {
                info.remove(QStringLiteral("question"));
                info.remove(QStringLiteral("title"));
                info.remove(QStringLiteral("request"));
            }
            info.insert(QStringLiteral("recent"), s->observation().value("recent"));
            agents.append(info);
        }
        reply({{"scope", "fleet"}, {"offline", offline}, {"agents", agents}});
        return;
    }

    auto *host = hostByKey(args.value("host").toString());
    QPointer<Session> target = host ? host->session(args.value("id").toString()) : nullptr;
    if (!target || target == origin || !host->connected() || !target->reachable()) {
        reply(problem("Unknown or disconnected target. Refresh with brief."));
        return;
    }
    if (tool == "inspect") {
        if (!host->supportsPeek() || target->kind() == "auth") {
            reply(problem("Screen unavailable. Check the terminal directly."));
            return;
        }
        host->request({{"t", "peek"}, {"id", target->id()}, {"lines", 50}, {"history", true}},
                      [this, origin, target, reply](const QCborMap &data) {
            if (!target || m_codexSupervisor != origin || data.value("lost").toBool() || target->kind() == "auth") {
                reply(problem("Screen unavailable"));
                return;
            }
            reply({{"agent", fleetAgentInfo(target)}, {"lines", data.value("lines")},
                   {"history", data.value("history").toArray()}});
        });
        return;
    }
    if (tool != "delegate" && tool != "answer") {
        reply(problem("Unknown Crew tool"));
        return;
    }
    if (m_review || !target->running() || target->skipPermissions() || !host->supportsSupervisor()) {
        reply(problem("Requires an updated daemon, a running agent with approvals enabled and no pending review."));
        return;
    }
    QCborMap command{{"t", tool}, {"id", target->id()}};
    QString instruction;
    if (tool == "answer") {
        const auto request = target->observation().value("request").toMap();
        const auto id = args.value("request").toString();
        const auto choice = args.value("choice").toString();
        if (!id.isEmpty() && request.value("id").toString() == id && target->kind() != "auth") {
            for (const auto &v : request.value("choices").toArray()) {
                const auto option = v.toMap();
                if (option.value("choice").toString() == choice)
                    instruction = tr("%1\n\nAnswer: %2").arg(request.value("question").toString(),
                                                           option.value("label").toString());
            }
        }
        if (instruction.isEmpty()) {
            reply(problem("Stale or unsupported question. Review in the terminal."));
            return;
        }
        command.insert(QStringLiteral("request"), id);
        command.insert(QStringLiteral("choice"), choice);
    } else {
        instruction = args.value("text").toString().trimmed();
        if (instruction.isEmpty() || instruction.startsWith('/') || instruction.toUtf8().size() > 4096 ||
            target->busy() || target->activity() == "blocked") {
            reply(problem("Expected an idle agent and a single plain instruction."));
            return;
        }
        for (auto c : instruction) {
            if (!c.isPrint() && !c.isSurrogate()) {
                reply(problem("Use a single line without control characters."));
                return;
            }
        }
        command.insert(QStringLiteral("text"), instruction);
    }
    host->request({{"t", "peek"}, {"id", target->id()}, {"lines", 1}},
                  [this, target, origin, reply, instruction, command](const QCborMap &snapshot) mutable {
        if (m_review || !origin || origin != m_codexSupervisor || !target || !snapshot.contains(QStringLiteral("revision"))) {
            reply(problem("Review unavailable"));
            return;
        }
        command.insert(QStringLiteral("revision"), snapshot.value("revision"));
        m_review = [this, target, origin, reply, command](bool accepted) {
            if (!accepted || !origin || m_codexSupervisor != origin || !origin->running() ||
                !target || !target->running() || !target->host() || target->skipPermissions()) {
                reply(problem("Cancelled or expired. No action taken."));
                return;
            }
            target->host()->request(command, [reply](const QCborMap &result) {
                if (result.value("lost").toBool())
                    reply(problem("Connection lost. Outcome unknown. Check before retrying."));
                else if (!result.value("ok").toBool())
                    reply(problem("Agent or prompt changed. Review in terminal."));
                else
                    reply({{"submitted", true}});
            });
        };
        m_reviewTimeout.start(40000);
        emit reviewRequested(tr("%1 on %2").arg(target->name(), target->host()->name()), instruction);
    });
}
