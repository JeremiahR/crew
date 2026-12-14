#pragma once

#include "value.h"
#include <functional>

namespace crewd {
std::string supervisorCommand(const std::string &program, const std::string &conversation);
int runSupervisorMcp(const std::function<bool(const Value &, Value *)> &call);
}
