# 📖 Deep-Dive Knowledge Transfer: Jenkins Shared Library & DevSecOps Pipeline

เอกสารฉบับนี้จัดทำขึ้นเพื่อใช้เป็นคู่มือส่งมอบงาน (Knowledge Transfer) สำหรับทีมงาน DevSecOps โดยเจาะลึกสถาปัตยกรรมของ Jenkins Shared Library, แนวคิดการออกแบบ, โฟลว์การทำงาน และโครงสร้างไฟล์ เพื่อให้ทีมสามารถทำความเข้าใจ ดูแลรักษา และต่อยอดระบบต่อไปได้อย่างยั่งยืน

---

## 1. System Architecture & Flow (สถาปัตยกรรมและ Workflow)

สถาปัตยกรรมของระบบนี้ถูกออกแบบมาเพื่อทำ CI/CD และ GitOps (ArgoCD) อย่างเต็มรูปแบบ โดยผสมผสานเครื่องมือ DevSecOps เข้าไปในทุกขั้นตอนของ Pipeline

### 🐳 Infrastructure & Environment (Jenkins + Docker)
- **`docker-compose.yaml`**: เป็นตัวกำหนดโครงสร้างพื้นฐานของ Jenkins โดยจุดเด่นคือการ **Mount Volumes สำหรับ Cache** ถาวร (เช่น `npm_cache`, `yarn_cache`, `pip_cache`, `trivy_cache`, `sonar_cache`) ซึ่งช่วยลดเวลา Build และ Scan ลงอย่างมาก นอกจากนี้ยังมีการ Mount `/var/run/docker.sock` เพื่อให้ Jenkins สามารถสั่งงาน Docker (Docker-in-Docker หรือ Docker-out-of-Docker) ได้
- **`Dockerfile`**: Custom Jenkins Image ที่บรรจุอาวุธสำหรับ DevSecOps ไว้ครบมือ เช่น `Docker Buildx` (สำหรับ Build Image แบบมี Cache), `Kustomize`, `ArgoCD CLI`, `Trivy`, `Sonar-Scanner`, `yq` และ `Semantic-release` ทำให้ Pipeline ไม่ต้องเสียเวลาดาวน์โหลดเครื่องมือเหล่านี้ในทุกๆ รอบการรัน

### 🔄 Pipeline End-to-End Flow
เมื่อมีการ Commit โค้ดหรือกดรัน Pipeline ระบบจะทำงานตามลำดับใน `vars/generalPipeline.groovy` ดังนี้:
1. **Setup & Config Parse**: อ่านค่า `cfg` จาก `Jenkinsfile` (เช่น `Jenkinsfile_Backend_Example.groovy`) และใช้คลาสใน `src/` จัดการแปลงค่า
2. **Setup Workspace & CI**: Checkout Source Code และสร้างไฟล์ที่จำเป็นสำหรับการ Release (`release.config.js`)
3. **Unit Test & Security Scans (SAST, Secret, SCA)**: รันเทสต์และสแกนโค้ด (SonarQube, Gitleaks, Trivy FS)
4. **Quality Gate**: ประเมินผลสแกน หากไม่ผ่านเกณฑ์ Pipeline จะหยุดหรือแจ้งเตือน
5. **Create Release & Versioning**: คำนวณ Version ถัดไปโดยอัตโนมัติด้วย Semantic Release
6. **Build Docker Image**: ใช้ `Docker Buildx` ดึง Cache ชั้นต่างๆ มาช่วยให้การ Build เร็วขึ้น แล้วได้ Image Tag เป็น Version ล่าสุด
7. **Trivy Image Scan & SBOM**: สแกน Image ก่อน Push จริง (FINAL Gate) พร้อมสร้างเอกสาร SBOM
8. **Push Image**: อัปโหลดขึ้น GitLab Registry
9. **Update Manifests (GitOps)**: นำ Image Tag ใหม่ และ Config ต่างๆ ไปสร้าง/อัปเดตไฟล์ Kustomize (`base` และ `overlays`) และ Push ลง Manifest Repository
10. **Sync ArgoCD & Rollout**: สั่งให้ ArgoCD Sync หากเป็นแบบ Canary จะหยุดชั่วคราวเพื่อรอรัน DAST Scan ก่อนปล่อย 100%
11. **Health Check & Notify**: ตรวจสอบสถานะ Pods และส่งแจ้งเตือน

---

## 2. File-by-File Breakdown (เจาะลึกไฟล์สำคัญ)

ระบบแบ่งโค้ดออกเป็นสองส่วนหลักคือ `vars/` (Pipeline Steps) และ `src/` (Core Logic Classes)

### โฟลเดอร์ `vars/` (Global Pipeline Steps)
- **`vars/generalPipeline.groovy`**
  - **หน้าที่**: เป็น Orchestrator หลักที่ร้อยเรียง Stage ต่างๆ ของ Jenkins Pipeline
  - **Logic สำคัญ**: โครงสร้างแบบ Declarative Pipeline ที่มีการแยก Stage ชัดเจน ใช้ `when { expression { ... } }` เพื่อตัดสินใจว่าจะข้ามหรือรัน Stage ใดโดยอิงจาก `config.pipelineMode`
  - **Dependency**: ถูกเรียกใช้โดยตรงจาก `Jenkinsfile` ของแอปพลิเคชัน และมันจะไปเรียกใช้ไฟล์อื่นใน `vars/` (เช่น `ciSetup`, `myDocker`, `trivy`, `argocd`)

- **`vars/myDocker.groovy`**
  - **หน้าที่**: รับผิดชอบเรื่อง Docker Build และ Push
  - **Logic สำคัญ**: ใช้คำสั่ง `docker buildx build` โดยมีการกำหนด `--cache-from` และ `--cache-to` เพื่อดึงและเก็บ Layer Cache ไว้บน GitLab Registry ทำให้ลดเวลา Build ในครั้งถัดไปได้อย่างมหาศาล
  - **Snippet**:
    ```groovy
    docker buildx build ${noCacheFlg} \
        --builder ${builderName} \
        --cache-from=type=registry,ref=${cacheImage} \
        --cache-to=type=registry,ref=${cacheImage},mode=max \
        -t ${localTag} ${contextDir}
    ```

- **`vars/updateManifests.groovy`**
  - **หน้าที่**: ตัวเชื่อมระหว่าง Pipeline กับ Kustomize Logic
  - **Logic สำคัญ**: รวบรวมข้อมูลจากการ Build (เช่น Image Tag, Environment, Probe) และส่งต่อไปยัง `vars/kustomize.groovy` เพื่อทำการแก้ไขไฟล์ YAML สำหรับ GitOps

### โฟลเดอร์ `src/org/devops/` (Object-Oriented Logic)
- **`src/org/devops/ConfigParser.groovy`**
  - **หน้าที่**: จัดการ Merge ข้อมูล Configuration จาก Jenkinsfile เข้ากับ Parameters ของ Jenkins Job
  - **Logic สำคัญ**: ทำการ Normalize ข้อมูลประเภท String (Yes/No, True/False) ให้อยู่ในฟอร์แมตมาตรฐานเพื่อลดข้อผิดพลาด ปรับเปลี่ยน `pipelineMode` เช่น ถ้าเลือกรันแบบ `deploy-only` จะบังคับปิดการเทสต์และรีบิลด์

- **`src/org/devops/kustomize/BaseGenerator.groovy`**
  - **หน้าที่**: สร้างไฟล์ Kubernetes Manifests ขั้นพื้นฐาน (Base)
  - **Logic สำคัญ**: เคลียร์ไฟล์เก่าออก และเขียนไฟล์ YAML พื้นฐาน (`deployment.yaml`, `service.yaml`, `hpa.yaml`, `rollout.yaml`) ขึ้นมาใหม่ด้วยการแทนที่ Template String (ใช้ `.tmpl`) โดยอิงตาม Config เช่น ถ้าแอปนี้ใช้ Canary จะสร้าง `rollout.yaml` แทน `deployment.yaml`

- **`src/org/devops/kustomize/OverlayUpdater.groovy`**
  - **หน้าที่**: อัปเดต Kustomize Overlays ตาม Environment (`test`, `dev`, `prd`)
  - **Logic สำคัญ**: ไฟล์นี้จะรัน `kustomize edit set image` เพื่อเปลี่ยน Image Tag ถัดมาจะเช็คว่ามีการตั้งค่า Environment Variables หรือการ Mount Volume หรือไม่ หากมี จะสร้างโค้ดส่วนนั้นเป็น Patch File (`patch-overrides.yaml`) และสั่ง `kustomize edit add patch` เพื่อเตรียม Push ลง GitOps Repo

---

## 3. Code Explanation (สไตล์การเขียนโค้ดและเหตุผล)

### ทำไมถึงต้องแยกคลาสไว้ใน `src/` แทนที่จะเขียนรวบใน `vars/` ทั้งหมด?
การเขียน Script Pipeline ยาวๆ ไว้ในไฟล์เดียว (หรือใน `vars/` ทั้งหมด) จะทำให้โค้ดบวม อ่านยาก และเป็น Spaghetti Code. โปรเจกต์นี้จึงใช้แนวทาง **Separation of Concerns**:
- **`vars/`**: ทำตัวเป็น DSL (Domain Specific Language) เปรียบเสมือนปุ่มกดของ Jenkins เพื่อให้ Jenkinsfile เรียกใช้งานได้ง่ายและดูคลีน
- **`src/`**: ทำตัวเป็น "สมอง" (Business Logic) การเขียนเป็น Groovy Classes ทำให้เราสามารถทำ Object-Oriented Programming (OOP) ได้ สามารถสร้าง Method เพื่อคำนวณข้อมูลเฉพาะทาง (เช่น เรื่อง Kustomize) โดยไม่ไปผูกติดกับ Pipeline ทำให้ดูแลรักษาง่าย (Maintainability) และสามารถเขียน Unit Test ได้ง่ายในอนาคต

### การจัดการ Object (Config Map) ของแอปพลิเคชัน
ใน `Jenkinsfile_Backend_Example.groovy` เราจะเห็นการประกาศตัวแปร `def cfg = [...]` เป็น Groovy Map ขนาดใหญ่:
```groovy
def cfg = [
  projectName : 'backend-sample-app',
  deployment: [
    namespace     : 'default',
    containerPort : 30005,
  ],
  // ...
]
generalPipeline(cfg)
```
**เหตุผล**: 
1. **Centralized Configuration**: นักพัฒนาสามารถกำหนดค่าทุกอย่างของแอปพลิเคชัน (ภาษา, พอร์ต, การสเกล, GitOps) ได้จบที่ไฟล์เดียว โดยไม่ต้องไปแก้โค้ดใน Library
2. **Extensibility**: เมื่อระบบส่งต่อ Object `cfg` เข้ามา `ConfigParser` สามารถเติมค่า Defaults เข้าไปได้ง่าย หรือหากต้องการเพิ่ม Config ใหม่ในอนาคต ก็เพียงแค่เพิ่ม Key ใน Map โดยไม่กระทบโครงสร้างเก่า

---

## 4. How to Extend (การต่อยอดและเพิ่มฟีเจอร์)

### กรณีที่ 1: การเพิ่ม Environment Variable ใหม่ให้แอปพลิเคชัน
**โจทย์**: Developer ต้องการเพิ่มตัวแปร `API_KEY` ให้กับ Backend
**วิธีแก้**:
1. ให้นักพัฒนาแก้ไฟล์ `Jenkinsfile` ของแอปพลิเคชัน ในส่วนของบล็อก `deployment.env`:
   ```groovy
   deployment: [
     env: [
       HOSTNAME: '0.0.0.0',
       API_KEY: 'your-value-here' // <-- เพิ่มตรงนี้
     ]
   ]
   ```
2. โค้ดในส่วนของ `src/org/devops/kustomize/OverlayUpdater.groovy` จะวนลูปเช็ค `config.env` อัตโนมัติ และสร้าง Patch YAML เพื่อแปะเข้าใน Kubernetes Deployment/Rollout โดยอัตโนมัติ ไม่ต้องแก้โค้ดที่ Shared Library เลย!

### กรณีที่ 2: การเพิ่มฟังก์ชันสแกน Security ตัวใหม่ (เช่น Checkov สำหรับ IaC)
**โจทย์**: ทีม DevSecOps ต้องการเพิ่ม Checkov สแกนไฟล์ Kubernetes / Terraform
**ขั้นตอนการทำงาน**:
1. **อัปเดต Dockerfile**: เพิ่มคำสั่งติดตั้ง Checkov เข้าไปใน Image ของ Jenkins 
   ```dockerfile
   RUN pip install checkov
   ```
   จากนั้น Build และอัปเดต Jenkins Image ของ `docker-compose.yaml`
2. **สร้าง Step ใหม่ใน `vars/`**: สร้างไฟล์ `vars/checkov.groovy`
   ```groovy
   def call(Map config) {
       echo "Running Checkov Scan..."
       sh "checkov -d . --output junitxml > checkov-report.xml"
       // เพิ่ม logic เช็ค Pass/Fail
   }
   ```
3. **เรียกใช้งานใน Pipeline**: ไปแก้ไขที่ไฟล์ `vars/generalPipeline.groovy` หรือ `vars/runSecurityScans.groovy` ภายใน Stage `Security & Quality Scan`
   ```groovy
   stage('Security & Quality Scan') {
       steps {
           script {
               // ... สแกนเดิมที่มีอยู่ ...
               checkov(config) // <-- เพิ่มบรรทัดนี้
           }
       }
   }
   ```
4. **จัดการ Quality Gate**: อัปเดตเงื่อนไขใน Stage `Quality Gate` (ใน `vars/generalPipeline.groovy`) เพื่อหยุด Pipeline หากผลสแกนของ Checkov ล้มเหลว

---
*จัดทำขึ้นเพื่อให้การส่งมอบงานและการพัฒนาต่อยอดในระยะยาวเป็นไปอย่างราบรื่นและมีมาตรฐานสูงสุด*