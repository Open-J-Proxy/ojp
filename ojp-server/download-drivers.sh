#!/bin/bash

##############################################################################
# OJP Open Source JDBC Driver Downloader
#
# This script resolves open source JDBC drivers (H2, PostgreSQL, MySQL,
# MariaDB) into ojp-libs for runtime loading by OJP Server. A source
# checkout uses Maven; a standalone distribution downloads from Central.
#
# Usage:
#   ./download-drivers.sh [target-directory]
#
# Arguments:
#   target-directory  Optional. Directory where drivers will be downloaded.
#                     Default: ./ojp-libs
#
# Examples:
#   ./download-drivers.sh              # Downloads to ./ojp-libs
#   ./download-drivers.sh /opt/ojp/libs  # Downloads to /opt/ojp/libs
#
##############################################################################

set -e  # Exit on error

# Color output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m' # No Color

# Standalone fallback versions; keep aligned with the root Maven properties.
H2_VERSION="2.3.232"
POSTGRESQL_VERSION="42.7.8"
MYSQL_VERSION="9.5.0"
MARIADB_VERSION="3.5.2"

# Maven Central base URL
MAVEN_CENTRAL="https://repo1.maven.org/maven2"

# Target directory (default or from argument)
TARGET_DIR="${1:-./ojp-libs}"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DRIVER_POM="$REPO_ROOT/scripts/odbc-jdbc-drivers/pom.xml"
if [[ -x "$REPO_ROOT/mvnw" && -f "$DRIVER_POM" ]]; then
    mkdir -p "$TARGET_DIR"
    TARGET_DIR="$(cd "$TARGET_DIR" && pwd)"
    required_drivers=(
        "h2-${H2_VERSION}.jar"
        "postgresql-${POSTGRESQL_VERSION}.jar"
        "mysql-connector-j-${MYSQL_VERSION}.jar"
        "mariadb-java-client-${MARIADB_VERSION}.jar"
    )
    if [[ -f "$TARGET_DIR/${required_drivers[0]}" \
        && -f "$TARGET_DIR/${required_drivers[1]}" \
        && -f "$TARGET_DIR/${required_drivers[2]}" \
        && -f "$TARGET_DIR/${required_drivers[3]}" ]]; then
        echo "JDBC drivers already exist in $TARGET_DIR; skipping Maven."
        exit 0
    fi
    for driver in h2 postgresql mysql mariadb; do
        "$REPO_ROOT/mvnw" --batch-mode -f "$DRIVER_POM" \
            "-Dodbc.database=$driver" "-Dodbc.drivers.directory=$TARGET_DIR" process-resources
    done
    echo "JDBC drivers copied to $TARGET_DIR using Maven."
    exit 0
fi

echo -e "${GREEN}OJP Open Source JDBC Driver Downloader${NC}"
echo "========================================"
echo ""

# Create target directory if it doesn't exist
if [ ! -d "$TARGET_DIR" ]; then
    echo -e "${YELLOW}Creating directory: $TARGET_DIR${NC}"
    mkdir -p "$TARGET_DIR"
fi

echo -e "Target directory: ${GREEN}$TARGET_DIR${NC}"
echo ""

# Function to download a driver
download_driver() {
    local name=$1
    local group_path=$2
    local artifact=$3
    local version=$4
    local jar_name="${artifact}-${version}.jar"
    local url="${MAVEN_CENTRAL}/${group_path}/${artifact}/${version}/${jar_name}"
    local target_file="${TARGET_DIR}/${jar_name}"
    
    echo -e "Downloading ${GREEN}${name}${NC} driver (v${version})..."
    
    # Check if file already exists
    if [ -f "$target_file" ]; then
        echo -e "  ${YELLOW}Already exists: $target_file${NC}"
        echo -e "  ${YELLOW}Skipping download.${NC}"
    else
        # Download using curl or wget
        if command -v curl &> /dev/null; then
            if curl -f -L -o "$target_file" "$url" 2>/dev/null; then
                echo -e "  ${GREEN}✓ Downloaded: $target_file${NC}"
            else
                echo -e "  ${RED}✗ Failed to download from: $url${NC}"
                rm -f "$target_file"
                return 1
            fi
        elif command -v wget &> /dev/null; then
            if wget -q -O "$target_file" "$url" 2>/dev/null; then
                echo -e "  ${GREEN}✓ Downloaded: $target_file${NC}"
            else
                echo -e "  ${RED}✗ Failed to download from: $url${NC}"
                rm -f "$target_file"
                return 1
            fi
        else
            echo -e "  ${RED}✗ Error: Neither curl nor wget is available${NC}"
            return 1
        fi
    fi
    
    echo ""
}

# Download all drivers
echo "Downloading JDBC drivers from Maven Central..."
echo ""

download_driver "H2" "com/h2database" "h2" "$H2_VERSION"
download_driver "PostgreSQL" "org/postgresql" "postgresql" "$POSTGRESQL_VERSION"
download_driver "MySQL" "com/mysql" "mysql-connector-j" "$MYSQL_VERSION"
download_driver "MariaDB" "org/mariadb/jdbc" "mariadb-java-client" "$MARIADB_VERSION"

echo "========================================"
echo -e "${GREEN}Download complete!${NC}"
echo ""
echo "Drivers downloaded to: $TARGET_DIR"
echo ""

# List downloaded files
if command -v ls &> /dev/null; then
    echo "Files in $TARGET_DIR:"
    ls -lh "$TARGET_DIR"/*.jar 2>/dev/null || echo "  (no JAR files found)"
fi

echo ""
echo -e "${GREEN}You can now start OJP Server with these drivers.${NC}"
echo "The drivers will be automatically loaded from the ojp-libs directory."
echo ""
echo "To use a custom path, set the ojp.libs.path system property:"
echo "  java -Dojp.libs.path=$TARGET_DIR -jar ojp-server-<version>.jar"
