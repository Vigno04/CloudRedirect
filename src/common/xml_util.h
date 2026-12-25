#pragma once

#include <cstdint>
#include <cstdlib>
#include <string>

namespace XmlUtil {

inline void AppendUtf8(std::string& out, uint32_t cp) {
    if (cp == 0 || cp > 0x10FFFFu) return;
    if (cp < 0x80u) {
        out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800u) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp < 0x10000u) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

inline std::string Unescape(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '&') {
            if (s.compare(i, 5, "&amp;") == 0)  { out.push_back('&');  i += 4; continue; }
            if (s.compare(i, 4, "&lt;") == 0)   { out.push_back('<');  i += 3; continue; }
            if (s.compare(i, 4, "&gt;") == 0)   { out.push_back('>');  i += 3; continue; }
            if (s.compare(i, 6, "&quot;") == 0) { out.push_back('"');  i += 5; continue; }
            if (s.compare(i, 6, "&apos;") == 0) { out.push_back('\''); i += 5; continue; }
            if (i + 3 < s.size() && s[i + 1] == '#') {
                size_t semi = s.find(';', i + 2);
                if (semi != std::string::npos && semi - i <= 10) {
                    int base = 10;
                    size_t numStart = i + 2;
                    if (s[numStart] == 'x' || s[numStart] == 'X') {
                        base = 16;
                        ++numStart;
                    }
                    if (numStart < semi) {
                        std::string numStr = s.substr(numStart, semi - numStart);
                        char* endPtr = nullptr;
                        unsigned long cp = std::strtoul(numStr.c_str(), &endPtr, base);
                        if (endPtr && *endPtr == '\0' && cp > 0 && cp <= 0x10FFFFul) {
                            AppendUtf8(out, static_cast<uint32_t>(cp));
                            i = semi;
                            continue;
                        }
                    }
                }
            }
        }
        out.push_back(s[i]);
    }
    return out;
}

inline std::string Escape(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        switch (c) {
            case '&':  out += "&amp;";  break;
            case '<':  out += "&lt;";   break;
            case '>':  out += "&gt;";   break;
            case '"':  out += "&quot;"; break;
            case '\'': out += "&apos;"; break;
            default:   out.push_back(c); break;
        }
    }
    return out;
}

} // namespace XmlUtil
