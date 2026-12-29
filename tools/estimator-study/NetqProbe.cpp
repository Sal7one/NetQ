#include "netq/netq.h"
#include <iomanip>
#include <iostream>
#include <sstream>
#include <string>

int main() {
    std::cout << std::setprecision(17);
    std::string line;
    while (std::getline(std::cin, line)) {
        auto* ema = netq_ema_create(0.05);
        if (!ema) return 1;
        std::istringstream input(line);
        double value;
        const char* separator = "";
        while (input >> value) {
            std::cout << separator << netq_ema_add_sample(ema, value);
            separator = " ";
        }
        std::cout << '\n';
        netq_ema_destroy(ema);
    }
}
